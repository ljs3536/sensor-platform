"""통합 현장 센서 상태 감시(`site_watch`) 워커 및 외부 알람 통지 훅(`AlertNotifier`).

> Phase B 이후: 이 작업은 Spring(`com.sensorplatform.jobs`)이 담당한다. 이 워커는 기본 비활성이며
> 되돌림용으로만 남아 있다(`SITE_WATCH_ENABLED`/`RETENTION_ENABLED`). Phase D4에서 삭제한다.
> 판정 규칙을 바꾸면 Java도 같이 고치고 `tests/make_site_watch_golden.py`로 정답 파일을 다시 만든다.

역할 및 책임:
- MQTT Ingestor 수신 연결(`/health/ready`)이 정상일 때 등록된 모든 현장 센서(`device`, `sensor_config`,
  `srss_limit`, 최신 `measurement`·`ai_infer`, 최근 패킷 시각)를 주기적으로 평가한다.
- 최근 패킷 간격 중앙값과 설정 주기(`SENSING_PERIOD`)로 기대 수신 간격을 추정해 연결 상태
  (`ok`/`late`/`lost`/`stopped`/`offline`/`none`/`unknown`)를 판정한다.
- 진동(PIEZO/ADXL) 8종 우선순위(`alarm > lost > warn > late > caution > good > ok > idle`)와
  초음파(ULTRASONIC) 6종 우선순위(`alarm > lost > late > good > ok > idle`)로 종합 상태를 결정하고
  `site_state`/`site_state_history`에 기록한다.
- `alarm` 또는 `lost`로 상태가 전이되면 등록된 `AlertNotifier`(로그 및 선택적 Webhook)를 호출한다.

주요 연동 대상:
- MariaDB(`device`, `sensor_config`, `srss_limit`, `measurement`, `ai_infer`, `packet`, `site_state*`),
  MQTT Ingestor(`/health/ready`), 외부 Webhook(`ALERT_WEBHOOK_URL`), `app.limits`, `app.main`.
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
from app.workers.heartbeat import Heartbeat

logger = logging.getLogger("sensor_compute_ai.site_watch")

# 연결 지연 판정 배수(1배+30초 이내 ok, 2배+30초 이내 late, 초과 lost) 및 최소 기대 주기(60초)
LINK_OK_FACTOR = 1.0
LINK_LATE_FACTOR = 2.0
LINK_GRACE_S = 30.0
SAME_MEASURE_S = 2.0
MIN_MEASURES = 3
MIN_INTERVAL_S = 60.0
AXIS_RANK = {"X": 0, "Y": 1, "Z": 2}
# Spring SiteWatchJob.LOCK_NAME과 같은 이름: 과도기에 양쪽이 켜져 있어도 한 번에 한 곳만 점검한다.
LOCK_NAME = "job_site_watch"


class AlertNotifier(ABC):
    """외부 알람 통지 훅 인터페이스 (이메일·SMS·Webhook·사내 메신저 확장용)."""

    @abstractmethod
    def notify(self, event: dict[str, Any]) -> None:
        """alarm / lost 전이 이벤트 통지."""


class LogAlertNotifier(AlertNotifier):
    """기본 알람 통지 구현: `alarm`/`lost` 전이 이벤트를 WARNING 로그로 기록한다."""

    def notify(self, event: dict[str, Any]) -> None:
        """상태 전이 이벤트 핵심 필드(MAC, 이름, 센서 종류, 이전->현재 상태)를 로깅한다."""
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
    """HTTP POST JSON Webhook 알람 통지 구현(`ALERT_WEBHOOK_URL` 설정 시 활성화)."""

    def __init__(self, url: str, timeout_s: float = 5.0) -> None:
        """대상 Webhook URL과 HTTP 요청 타임아웃(초)을 설정한다."""
        self.url = url
        self.timeout_s = timeout_s

    def notify(self, event: dict[str, Any]) -> None:
        """상태 전이 이벤트 JSON을 지정 URL로 POST 전송한다(전송 실패 시 경고 로그만 기록)."""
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
    """최근 패킷 `(received_at, sensor_type, axis)` 목록을 측정 회차별 대표 시각 리스트로 묶는다.

    - ADXL: 연속된 `X -> Y -> Z` 3축 패킷은 1회 측정으로 간주해 새 세트 시작 시각만 기록한다.
    - ULTRASONIC: `SAME_MEASURE_S`(2초) 이내 연속 수신은 동일 측정 회차로 합친다.
    """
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
    """`sensor_config.payload` JSON 문자열을 안전하게 딕셔너리로 파싱한다."""
    if isinstance(raw, dict):
        return raw
    try:
        val = json.loads(raw or "{}")
        return val if isinstance(val, dict) else {}
    except (TypeError, ValueError):
        return {}


def _expected_interval(recent_times: list[tuple[Any, str, str]], config: dict[str, Any]) -> float | None:
    """실측 측정 간격 중앙값과 센서 설정 `SENSING_PERIOD` 중 큰 값(최소 60초)을 기대 수신 주기로 산출한다."""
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
    # 실측 간격이 설정 주기보다 길면 실측 기준을 채택해 오탐(false lost)을 줄인다.
    interval = measured if (measured is not None and measured >= period) else period
    return max(interval, MIN_INTERVAL_S)


def evaluate_sensor_state(row: dict[str, Any], receiver_on: bool, now_naive: datetime) -> dict[str, Any]:
    """센서 1대의 연결 상태(`link`), 알람 등급(`alarm`), 종합 상태(`state`)를 통합 판정한다.

    Args:
        row: `device`·`sensor_config`·`srss_limit`·최신 `measurement`/`ai_infer`·`recent_times` 조인 행.
        receiver_on: MQTT Ingestor 수신기 연결 상태.
        now_naive: 현재 KST naive 시각.

    Returns:
        `{mac, name, kind, state, link, alarm}` 평가 결과 딕셔너리.
    """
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
    """현장 센서 상태를 주기적으로 점검·기록하고 알람 전이를 통지하는 백그라운드 워커."""

    def __init__(
        self,
        settings: Settings,
        db: Database,
        notifiers: list[AlertNotifier] | None = None,
    ) -> None:
        """감시 주기 설정, DB, 알람 통지 훅 목록(기본 로그 + 선택적 Webhook)을 초기화한다."""
        self.settings = settings
        self.db = db
        self.notifiers: list[AlertNotifier] = list(notifiers) if notifiers is not None else [LogAlertNotifier()]
        if notifiers is None and settings.alert_webhook_url:
            self.notifiers.append(WebhookAlertNotifier(settings.alert_webhook_url))
        self._stop = threading.Event()
        self._thread: threading.Thread | None = None
        self.heartbeat = Heartbeat(db, "site_watch", settings.site_watch_interval_s, settings.compute_role)

    def start(self) -> None:
        """현장 상태 감시 데몬 스레드(`worker-site-watch`)를 시작한다."""
        if self._thread is not None and self._thread.is_alive():
            return
        self._stop.clear()
        self._thread = threading.Thread(target=self._loop, name="worker-site-watch", daemon=True)
        self._thread.start()
        logger.info("SiteWatchWorker started (interval=%.1fs)", self.settings.site_watch_interval_s)

    def stop(self, timeout: float = 5.0) -> None:
        """중지 이벤트를 설정하고 데몬 스레드 종료를 최대 `timeout`초 대기한다."""
        self._stop.set()
        if self._thread is not None and self._thread.is_alive():
            self._thread.join(timeout=timeout)
        self._thread = None

    def is_receiver_connected(self) -> bool:
        """MQTT Ingestor의 `/health/ready`를 호출해 브로커 연결 상태(`mqtt_connected`)를 확인한다."""
        try:
            req = urllib.request.Request(f"{self.settings.ingestor_url}/health/ready", method="GET")
            with urllib.request.urlopen(req, timeout=3.0) as resp:
                data = json.loads(resp.read().decode("utf-8"))
                return bool(data.get("mqtt_connected"))
        except Exception:
            return False

    def _fetch_site_rows(self) -> list[dict[str, Any]]:
        """표시 이름과 `visible=TRUE`가 설정된 모든 현장 센서의 최신 통계·AI·설정 및 최근 120개 패킷 시각을 조회한다."""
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
        """현장 전체 센서를 1회 점검해 `site_state`를 갱신하고 `alarm`/`lost` 전이 이벤트를 통지한다.

        수신기(MQTT Ingestor)가 끊긴 동안에는 오탐 `lost` 폭주를 막기 위해 점검을 건너뛴다.
        """
        connected = self.is_receiver_connected() if receiver_connected is None else bool(receiver_connected)
        if not connected:
            return []
        now = now_dt or now_kst()
        now_naive = parse_dt_naive_kst(now) or datetime.now()
        rows = self._fetch_site_rows()
        evaluated = [evaluate_sensor_state(r, True, now_naive) for r in rows]
        events = self.db.record_site_states(evaluated, now)
        # 심각 전이(alarm 또는 lost)만 등록된 AlertNotifier 훅으로 외부 통지한다.
        for ev in events:
            if ev["state"] in ("alarm", "lost"):
                for notifier in self.notifiers:
                    try:
                        notifier.notify(ev)
                    except Exception as exc:
                        logger.warning("AlertNotifier error: %s", exc)
        return events

    def run_cycle(self) -> tuple[str, dict[str, Any]]:
        """점검 1회 + 생존 신호. 수신기가 끊겨 점검을 보류한 경우도 신호는 남긴다(status=receiver_down)."""
        status, detail = "ok", {}
        try:
            if not self.is_receiver_connected():
                status = "receiver_down"
            elif not self.db.try_named_lock(LOCK_NAME, 0):
                # 다른 프로세스(Spring 등)가 점검 중: 그쪽이 신호를 남기므로 여기서는 건너뛴다.
                return "skipped", {"reason": "locked"}
            else:
                try:
                    events = self.check_once(receiver_connected=True)
                finally:
                    self.db.release_named_lock(LOCK_NAME)
                detail = {"events": len(events)}
        except Exception as exc:
            logger.warning("SiteWatchWorker error: %s", exc)
            status, detail = "error", {"error": str(exc)[:200]}
        self.heartbeat.beat(status, detail, force=True)
        return status, detail

    def _loop(self) -> None:
        """`site_watch_interval_s` 주기로 점검을 반복하고 매 주기 생존 신호를 남긴다."""
        self.heartbeat.beat("starting", force=True)
        while not self._stop.wait(self.settings.site_watch_interval_s):
            self.run_cycle()
