"""통합 센서 상태 감시(site_watch) 워커 + 외부 알람 통지 훅(AlertNotifier).

아키텍처 1.2 · 2.2 · 6장 · 보완사항 1.5:
- K8s 다중 spring-api Pod 중복 실행을 원천 차단하기 위해 compute-worker(replicas: 1)가 전담한다.
- 진동(PIEZO/ADXL) 8종 상태: alarm > lost > warn > late > caution > good > ok > idle
- 초음파(ULTRASONIC) 6종 상태: alarm > lost > late > good > ok > idle
- alarm / lost 전이 시 AlertNotifier 훅을 호출한다(로그 + 선택적 Webhook).
"""

from __future__ import annotations

import json
import logging
import statistics
import threading
import urllib.request
from abc import ABC, abstractmethod
from datetime import datetime
from typing import Any

from app import limits
from app.config import Settings, now_kst, parse_dt_naive_kst
from app.db import Database

logger = logging.getLogger("sensor_compute_ai.site_watch")

LINK_OK_FACTOR = 1.0
LINK_LATE_FACTOR = 2.0
LINK_GRACE_S = 30.0
SAME_MEASURE_S = 2.0
MIN_MEASURES = 3
MIN_INTERVAL_S = 60.0
AXIS_RANK = {"X": 0, "Y": 1, "Z": 2}


class AlertNotifier(ABC):
    """외부 알람 통지 훅 인터페이스 (이메일·SMS·Webhook·사내 메신저 확장용)."""

    @abstractmethod
    def notify(self, event: dict[str, Any]) -> None:
        """alarm / lost 전이 이벤트 통지."""


class LogAlertNotifier(AlertNotifier):
    def notify(self, event: dict[str, Any]) -> None:
        logger.warning(
            "[ALERT] mac=%s(%s) kind=%s %s -> %s (link=%s, alarm=%s, at=%s)",
            event.get("mac"),
            event.get("name") or "-",
            event.get("kind") or "-",
            event.get("prev_state"),
            event.get("state"),
            event.get("link"),
            event.get("alarm"),
            event.get("changed_at"),
        )


class WebhookAlertNotifier(AlertNotifier):
    def __init__(self, url: str, timeout_s: float = 5.0) -> None:
        self.url = url
        self.timeout_s = timeout_s

    def notify(self, event: dict[str, Any]) -> None:
        try:
            req = urllib.request.Request(
                self.url,
                data=json.dumps(event, ensure_ascii=False).encode("utf-8"),
                headers={"Content-Type": "application/json"},
                method="POST",
            )
            with urllib.request.urlopen(req, timeout=self.timeout_s):
                pass
        except Exception as exc:
            logger.warning("Webhook alert delivery failed (%s): %s", self.url, exc)


def _measure_times(entries: list[tuple[Any, str, str]]) -> list[datetime]:
    packets = []
    for when, kind, axis in entries:
        dt = parse_dt_naive_kst(when)
        if dt is not None:
            packets.append((dt, str(kind or "").upper(), str(axis or "").upper()))
    packets.sort(key=lambda p: p[0])
    result: list[datetime] = []
    last_rank: int | None = None
    prev_ultra: datetime | None = None
    for value, kind, axis in packets:
        if kind == "ADXL" and axis in AXIS_RANK:
            rank = AXIS_RANK[axis]
            if last_rank is None or rank <= last_rank:
                result.append(value)
            last_rank = rank
        elif kind == "ULTRASONIC":
            if prev_ultra is None or (value - prev_ultra).total_seconds() > SAME_MEASURE_S:
                result.append(value)
            prev_ultra = value
            last_rank = None
        else:
            result.append(value)
            last_rank = None
    return result


def _parse_json_dict(raw: Any) -> dict[str, Any]:
    if isinstance(raw, dict):
        return raw
    try:
        val = json.loads(raw or "{}")
        return val if isinstance(val, dict) else {}
    except (TypeError, ValueError):
        return {}


def _expected_interval(recent_times: list[tuple[Any, str, str]], config: dict[str, Any]) -> float | None:
    measured: float | None = None
    measures = _measure_times(recent_times)
    if len(measures) >= MIN_MEASURES:
        gaps = [(b - a).total_seconds() for a, b in zip(measures, measures[1:]) if (b - a).total_seconds() > 0]
        if gaps:
            measured = float(statistics.median(gaps))
    try:
        period = float(config.get("SENSING_PERIOD"))
    except (TypeError, ValueError):
        period = 0.0
    if measured is None and period <= 0:
        return None
    interval = measured if (measured is not None and measured >= period) else period
    return max(interval, MIN_INTERVAL_S)


def evaluate_sensor_state(row: dict[str, Any], receiver_on: bool, now_naive: datetime) -> dict[str, Any]:
    """진동(8종) 및 초음파(6종) 통합 상태 판정."""
    config = _parse_json_dict(row.get("config_payload"))
    last_dt = parse_dt_naive_kst(row.get("last_at"))
    age_s = None if last_dt is None else max(0.0, (now_naive - last_dt).total_seconds())
    interval = _expected_interval(row.get("recent_times") or [], config)

    # 1) 연결(link) 판정
    if not receiver_on:
        link = "offline"
    elif str(config.get("MODE", "")).strip() == "2" or str(config.get("SENSORTYPE", "")).strip() == "0":
        link = "stopped"
    elif age_s is None:
        link = "none"
    elif interval is None:
        link = "unknown"
    elif age_s <= interval * LINK_OK_FACTOR + LINK_GRACE_S:
        link = "ok"
    elif age_s <= interval * LINK_LATE_FACTOR + LINK_GRACE_S:
        link = "late"
    else:
        link = "lost"

    # 2) 센서 종류 결정
    kind = str(row.get("last_sensor") or "").strip().upper()
    if not kind:
        st_code = str(config.get("SENSORTYPE", "")).strip()
        if st_code in ("1", "3"):
            kind = "PIEZO"
        elif st_code in ("2", "4"):
            kind = "ADXL"
        elif "MODE" in config:
            kind = "ULTRASONIC"

    # 3) 알람(alarm) 및 종합 상태(state) 판정
    if kind == "ULTRASONIC":
        if row.get("ai_score") is None:
            alarm = "na"
        else:
            alarm = "over" if bool(row.get("ai_anomaly")) else "good"

        if alarm == "over":
            state = "alarm"
        elif link == "lost":
            state = "lost"
        elif link == "late":
            state = "late"
        elif link == "ok":
            state = "good" if alarm == "good" else "ok"
        else:
            state = "idle"
    else:
        zones = limits.zone_bounds(
            row.get("limit_mm_s") if row.get("limit_mm_s") is not None else limits.ZONE_LIMIT_DEFAULT,
            row.get("good_mm_s"),
            row.get("caution_mm_s"),
        )
        vibe_srss = row.get("vibe_srss_mms")
        if vibe_srss is None:
            alarm = "none" if kind in ("ADXL", "PIEZO") else "na"
        else:
            alarm = limits.zone_of(float(vibe_srss), zones)

        if alarm == "over":
            state = "alarm"
        elif link == "lost":
            state = "lost"
        elif alarm == "warn":
            state = "warn"
        elif link == "late":
            state = "late"
        elif link == "ok":
            if alarm == "caution":
                state = "caution"
            elif alarm == "good":
                state = "good"
            else:
                state = "ok"
        else:
            state = "idle"

    return {
        "mac": str(row["mac"]).strip().upper(),
        "name": str(row.get("display_name") or ""),
        "kind": kind,
        "state": state,
        "link": link,
        "alarm": alarm,
    }


class SiteWatchWorker:
    def __init__(
        self,
        settings: Settings,
        db: Database,
        notifiers: list[AlertNotifier] | None = None,
    ) -> None:
        self.settings = settings
        self.db = db
        self.notifiers: list[AlertNotifier] = list(notifiers) if notifiers is not None else [LogAlertNotifier()]
        if notifiers is None and settings.alert_webhook_url:
            self.notifiers.append(WebhookAlertNotifier(settings.alert_webhook_url))
        self._stop = threading.Event()
        self._thread: threading.Thread | None = None

    def start(self) -> None:
        if self._thread is not None and self._thread.is_alive():
            return
        self._stop.clear()
        self._thread = threading.Thread(target=self._loop, name="worker-site-watch", daemon=True)
        self._thread.start()
        logger.info("SiteWatchWorker started (interval=%.1fs)", self.settings.site_watch_interval_s)

    def stop(self, timeout: float = 5.0) -> None:
        self._stop.set()
        if self._thread is not None and self._thread.is_alive():
            self._thread.join(timeout=timeout)
        self._thread = None

    def is_receiver_connected(self) -> bool:
        try:
            req = urllib.request.Request(f"{self.settings.ingestor_url}/health/ready", method="GET")
            with urllib.request.urlopen(req, timeout=3.0) as resp:
                data = json.loads(resp.read().decode("utf-8"))
                return bool(data.get("mqtt_connected"))
        except Exception:
            return False

    def _fetch_site_rows(self) -> list[dict[str, Any]]:
        with self.db.cursor() as cur:
            cur.execute(
                """
                SELECT d.mac, d.display_name, d.last_at, d.last_sensor, d.kind_view,
                       sc.payload AS config_payload,
                       sl.limit_mm_s, sl.good_mm_s, sl.caution_mm_s,
                       m.srss_mms AS vibe_srss_mms, m.sensor_type AS vibe_sensor_type,
                       ai.score AS ai_score, ai.anomaly AS ai_anomaly
                FROM device d
                LEFT JOIN sensor_config sc ON sc.mac = d.mac
                LEFT JOIN srss_limit sl    ON sl.mac = d.mac
                LEFT JOIN measurement m    ON m.id = d.last_measurement_id
                LEFT JOIN ai_infer ai      ON ai.id = d.last_auto_infer_id
                WHERE TRIM(d.display_name) <> '' AND d.visible = TRUE
                ORDER BY d.display_name ASC, d.mac ASC
                """
            )
            rows = list(cur.fetchall())
            for row in rows:
                cur.execute(
                    """
                    SELECT received_at, sensor_type, axis
                    FROM packet
                    WHERE mac = %s
                    ORDER BY received_at DESC
                    LIMIT 120
                    """,
                    (row["mac"],),
                )
                times = cur.fetchall()
                row["recent_times"] = [
                    (r["received_at"], r["sensor_type"], r["axis"]) for r in reversed(times) if r.get("received_at")
                ]
        return rows

    def check_once(self, *, receiver_connected: bool | None = None, now_dt: datetime | None = None) -> list[dict[str, Any]]:
        connected = self.is_receiver_connected() if receiver_connected is None else bool(receiver_connected)
        if not connected:
            return []
        now = now_dt or now_kst()
        now_naive = parse_dt_naive_kst(now) or datetime.now()
        rows = self._fetch_site_rows()
        evaluated = [evaluate_sensor_state(r, True, now_naive) for r in rows]
        events = self.db.record_site_states(evaluated, now)
        for ev in events:
            if ev["state"] in ("alarm", "lost"):
                for notifier in self.notifiers:
                    try:
                        notifier.notify(ev)
                    except Exception as exc:
                        logger.warning("AlertNotifier error: %s", exc)
        return events

    def _loop(self) -> None:
        while not self._stop.wait(self.settings.site_watch_interval_s):
            try:
                self.check_once()
            except Exception as exc:
                logger.warning("SiteWatchWorker error: %s", exc)
