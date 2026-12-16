"""영향 버킷 전체 재계산 방식 진동(`measurement`) · 초음파(`ultra_stat`) 매시간 통계 워커.

역할 및 책임:
1. `worker_cursor`(`vibe_stat:all`, `ultra_stat:all`) 이후 `inserted_at` 안정구간(기본 3초)을 지난 신규 패킷에서
   영향받은 `(mac, sensor_type, hour)` 또는 `(mac, hour)` 버킷 목록만 추출한다.
2. 각 버킷은 해당 정각 1시간 구간(`[HH:00:00, HH+1:00:00)`)의 **전체 패킷**을 다시 조회해 처음부터 재계산 후 UPSERT한다.
   (스풀 재적재·CSV 가져오기로 과거 `received_at` 패킷이 늦게 유입돼도 기존 통계를 덮어쓰지 않고 정확히 합산한다.)
3. 초음파 dB 보정 설정 해시(`config_hash`) 변경을 감지하면 자동으로 `ultra_stat` 전체 재집계를 수행한다.
4. 진동 통계 갱신 후 영향받은 장치의 `device.last_measurement_id` 캐시를 최신 `measurement.id`로 동기화한다.
5. `POST /internal/stats/rebuild` 요청을 받아 비동기 전체 재집계를 단일 실행으로 조율한다.
6. 웹/작업 분리(`COMPUTE_ROLE=api|worker`) 시에도 두 프로세스가 같은 통계를 동시에 쓰지 않도록
   MariaDB 이름 잠금(`stats_compute`: 증분·재집계 직렬화, `stats_rebuild`: 재집계 1건)으로 조율하고,
   재집계 진행 여부는 잠금 보유 여부로 판정해 어느 프로세스에서 조회해도 같게 보인다.

주요 연동 대상:
- MariaDB(`packet`, `measurement`, `ultra_stat`, `stat_profile`, `stat_meta`, `ultra_stat_meta`, `worker_cursor`, `device`),
  `app.vibration_service`, `app.ultrasonic_db`, `app.decode`, `app.main`, NumPy.
"""

from __future__ import annotations

import hashlib
import json
import logging
import threading
import time
from contextlib import contextmanager
from datetime import datetime, timedelta
from typing import Any

import numpy as np

from app import ultrasonic_db
from app.config import Settings, format_dt_ms, format_hour_dt, now_kst, parse_dt_naive_kst
from app.workers.heartbeat import Heartbeat
from app.db import Database
from app.decode import decode_ultrasonic_hex, group_adxl_complete_sets
from app.vibration_service import (
    compute_adxl_set_stats,
    compute_piezo_packet_stats,
    default_stat_profile_settings,
)

logger = logging.getLogger("sensor_compute_ai.stats_worker")

ULTRA_STAT_VERSION = 2
HIST_STEP_DB = 0.5
LEQ_KEYS = ("overall_db", "peak_db", "floor_db", "band_low_db", "band_mid_db", "band_high_db")
VIBE_MEAN_KEYS = ("rms", "srss", "srss_mms", "x_mms", "y_mms", "z_mms")

ULTRA_CURSOR_KEY = "ultra_stat:all"
VIBE_CURSOR_KEY = "vibe_stat:all"


def _ultra_config_hash(db_config: dict[str, Any]) -> str:
    """초음파 통계 스키마 버전과 dB SPL 보정 설정의 SHA-1 앞 16자 해시를 계산한다(설정 변경 감지용)."""
    raw = json.dumps({"v": ULTRA_STAT_VERSION, "db": db_config}, sort_keys=True, separators=(",", ":")).encode("utf-8")
    return hashlib.sha1(raw).hexdigest()[:16]


def _band_db(values: np.ndarray) -> float | None:
    """주파수 대역 내 dB 값들을 에너지 합산(`10·log10(Σ 10^(L_i/10))`)으로 합성한다(오버플로 방지 log-sum-exp 적용)."""
    arr = np.asarray(values, dtype=np.float64)
    finite = arr[np.isfinite(arr)]
    if finite.size == 0:
        return None
    top = float(np.max(finite))
    total = float(np.sum(np.power(10.0, (finite - top) / 10.0)))
    if total <= 0 or not np.isfinite(total):
        return None
    return top + 10.0 * float(np.log10(total))


def _leq_list(values: list[float | None]) -> float | None:
    """패킷별 dB 값 목록의 등가연속음압레벨(`Leq = 10·log10(mean(10^(L_i/10)))`)을 계산한다."""
    valid = [float(v) for v in values if v is not None and np.isfinite(float(v))]
    if not valid:
        return None
    arr = np.asarray(valid, dtype=np.float64)
    top = float(np.max(arr))
    mean_pow = float(np.mean(np.power(10.0, (arr - top) / 10.0)))
    if mean_pow <= 0 or not np.isfinite(mean_pow):
        return None
    return top + 10.0 * float(np.log10(mean_pow))


def compute_ultrasonic_packet_metrics(sensor_data_hex: str, db_config: dict[str, Any]) -> dict[str, Any] | None:
    """초음파 패킷 1건에서 전체/대역별 dB SPL, 피크 주파수·dB, 노이즈 플로어, 돌출도, 히스토그램 빈을 계산한다.

    대역 구분: 저대역(25~35 kHz), 중대역(35~50 kHz), 고대역(50 kHz 이상).
    히스토그램 빈은 `HIST_STEP_DB`(0.5 dB) 단위 정수 인덱스이다.
    """
    try:
        amp, freq, _meta = decode_ultrasonic_hex(sensor_data_hex)
    except Exception:
        return None
    level = ultrasonic_db.to_db_spl(freq, amp, db_config)
    offset = float(db_config.get("offset_db", ultrasonic_db.DEFAULT_OFFSET_DB))
    # 노이즈 플로어와 피크 돌출도(prominence)는 주파수 보정 전 원시 dB 기준으로 산출한다.
    with np.errstate(divide="ignore", invalid="ignore"):
        raw = np.where(amp > 0, 20.0 * np.log10(amp), np.nan) + offset

    overall = _band_db(level)
    finite_mask = np.isfinite(level)
    if overall is None or not np.any(finite_mask):
        return None
    safe_level = np.where(finite_mask, level, -np.inf)
    peak_idx = int(np.argmax(safe_level))
    peak_db = float(level[peak_idx])
    peak_khz = float(freq[peak_idx])

    raw_finite = raw[np.isfinite(raw)]
    floor_db = float(np.median(raw_finite)) if raw_finite.size else None
    prominence = (
        float(raw[peak_idx]) - floor_db
        if floor_db is not None and np.isfinite(raw[peak_idx])
        else None
    )
    return {
        "overall_db": overall,
        "peak_db": peak_db,
        "peak_khz": peak_khz,
        "floor_db": floor_db,
        "prominence_db": prominence,
        "hist_bin": int(round(peak_db / HIST_STEP_DB)),
        "band_low_db": _band_db(level[(freq >= 25.0) & (freq < 35.0)]),
        "band_mid_db": _band_db(level[(freq >= 35.0) & (freq < 50.0)]),
        "band_high_db": _band_db(level[freq >= 50.0]),
    }


def aggregate_ultrasonic_hour_bucket(
    mac: str,
    hour_str: str,
    packet_rows: list[dict[str, Any]],
    db_config: dict[str, Any],
) -> dict[str, Any] | None:
    """특정 (mac, hour)의 전체 초음파 패킷으로 ultra_stat 1행을 처음부터 재계산한다."""
    metrics_list: list[tuple[dict[str, Any], dict[str, Any]]] = []
    for row in packet_rows:
        m = compute_ultrasonic_packet_metrics(row["sensor_data_hex"], db_config)
        if m is not None:
            metrics_list.append((row, m))
    if not metrics_list:
        return None

    hist: dict[str, int] = {}
    max_peak = -float("inf")
    max_peak_khz = 0.0
    for _row, m in metrics_list:
        b = str(m["hist_bin"])
        hist[b] = hist.get(b, 0) + 1
        if m["peak_db"] >= max_peak:
            max_peak = m["peak_db"]
            max_peak_khz = m["peak_khz"]

    prom_vals = [m["prominence_db"] for _, m in metrics_list if m["prominence_db"] is not None]
    times = [format_dt_ms(parse_dt_naive_kst(r["received_at"])) for r, _ in metrics_list]
    ids = [int(r["id"]) for r, _ in metrics_list]

    return {
        "mac": mac,
        "hour": hour_str,
        "packet_count": len(metrics_list),
        "overall_db": _leq_list([m["overall_db"] for _, m in metrics_list]),
        "overall_db_max": max(m["overall_db"] for _, m in metrics_list),
        "peak_db": _leq_list([m["peak_db"] for _, m in metrics_list]),
        "peak_db_max": max_peak,
        "peak_khz": max_peak_khz,
        "band_low_db": _leq_list([m["band_low_db"] for _, m in metrics_list]),
        "band_mid_db": _leq_list([m["band_mid_db"] for _, m in metrics_list]),
        "band_high_db": _leq_list([m["band_high_db"] for _, m in metrics_list]),
        "floor_db": _leq_list([m["floor_db"] for _, m in metrics_list]),
        "prominence_db": float(np.mean(prom_vals)) if prom_vals else None,
        "peak_hist": json.dumps({k: hist[k] for k in sorted(hist, key=int)}, separators=(",", ":")),
        "first_at": min(times),
        "last_at": max(times),
        "first_id": min(ids),
        "through_id": max(ids),
    }


def aggregate_vibration_hour_bucket(
    profile_id: int,
    mac: str,
    sensor_type: str,
    hour_str: str,
    packet_rows: list[dict[str, Any]],
    profile_settings: dict[str, Any],
) -> dict[str, Any] | None:
    """특정 (mac, sensor_type, hour)의 전체 진동 패킷으로 measurement 1행을 처음부터 재계산한다."""
    items: list[tuple[dict[str, Any], str, int, int]] = []
    if sensor_type == "ADXL":
        by_source: dict[str, list[dict[str, Any]]] = {}
        for r in packet_rows:
            by_source.setdefault(str(r.get("source") or ""), []).append(r)
        for _src, src_rows in by_source.items():
            src_rows.sort(key=lambda r: int(r["id"]))
            for found in group_adxl_complete_sets(src_rows):
                try:
                    st = compute_adxl_set_stats(found, profile_settings)
                except Exception:
                    continue
                when = max(format_dt_ms(parse_dt_naive_kst(found[a]["received_at"])) for a in ("X", "Y", "Z"))
                ids = [int(found[a]["id"]) for a in ("X", "Y", "Z")]
                items.append((st, when, min(ids), max(ids)))
    else:
        for r in sorted(packet_rows, key=lambda x: int(x["id"])):
            try:
                st = compute_piezo_packet_stats(r, profile_settings)
            except Exception:
                continue
            when = format_dt_ms(parse_dt_naive_kst(r["received_at"]))
            pid = int(r["id"])
            items.append((st, when, pid, pid))

    if not items:
        return None

    stats_list = [x[0] for x in items]
    times = [x[1] for x in items]
    rates = {s["sample_rate"] for s in stats_list}
    counts = {s["sample_count"] for s in stats_list}

    def _mean(key: str) -> float | None:
        vals = [float(s[key]) for s in stats_list if s.get(key) is not None]
        return float(np.mean(vals)) if vals else None

    return {
        "profile_id": int(profile_id),
        "mac": mac,
        "sensor_type": sensor_type,
        "hour": hour_str,
        "srss_mms": _mean("srss_mms"),
        "srss_mms_max": float(max(s["srss_mms"] for s in stats_list)),
        "x_mms": _mean("x_mms"),
        "y_mms": _mean("y_mms"),
        "z_mms": _mean("z_mms"),
        "srss": _mean("srss"),
        "rms": _mean("rms"),
        "peak": float(max(s["peak"] for s in stats_list)),
        "set_count": len(stats_list),
        "first_at": min(times),
        "last_at": max(times),
        "received_at": max(times),
        "first_id": min(x[2] for x in items),
        "through_id": max(x[3] for x in items),
        "g_per_lsb": stats_list[-1]["g_per_lsb"],
        "sample_rate": next(iter(rates)) if len(rates) == 1 else None,
        "sample_count": next(iter(counts)) if len(counts) == 1 else None,
    }


def _hour_range(hour_str: str) -> tuple[str, str]:
    """정각 버킷 문자열로부터 반개구간 `[해당 정각, +1시간)` MariaDB `DATETIME(3)` 범위를 반환한다."""
    dt = parse_dt_naive_kst(hour_str)
    assert dt is not None
    start = dt.replace(minute=0, second=0, microsecond=0)
    end = start + timedelta(hours=1)
    return format_dt_ms(start), format_dt_ms(end)


LOCK_COMPUTE = "stats_compute"
LOCK_REBUILD = "stats_rebuild"
COMPUTE_LOCK_WAIT_S = 600.0


class StatsWorker:
    """진동/초음파 통합 매시간 통계 워커 + 비동기 재집계 관리자."""

    def __init__(self, settings: Settings, db: Database) -> None:
        """스케줄 폴링 설정, DB, 통계 연산 직렬화 락(`_compute_lock`) 및 재집계 상태 락을 초기화한다."""
        self.settings = settings
        self.db = db
        self._stop = threading.Event()
        self._thread: threading.Thread | None = None
        self._compute_lock = threading.Lock()
        self._rebuild_lock = threading.Lock()
        self._rebuilding = False
        self._rebuild_target = ""
        role = getattr(settings, "compute_role", "all")
        self.heartbeat = Heartbeat(db, "stats", settings.stats_poll_s, role)
        self.rebuild_beat = Heartbeat(db, "stats_rebuild", settings.stats_poll_s, role)

    @contextmanager
    def _compute_guard(self, wait: bool):
        """같은 프로세스(스레드 락) + 다른 프로세스(DB 이름 잠금) 모두에서 통계 계산을 1건으로 직렬화한다.

        증분(`wait=False`)은 잠금이 바쁘면 이번 주기를 건너뛰고(재집계가 어차피 다 덮음),
        재집계(`wait=True`)는 진행 중인 증분이 끝날 때까지 최대 10분 기다린다.
        """
        with self._compute_lock:
            got = self.db.try_named_lock(LOCK_COMPUTE, COMPUTE_LOCK_WAIT_S if wait else 0.0)
            try:
                yield got
            finally:
                if got:
                    self.db.release_named_lock(LOCK_COMPUTE)

    def status(self) -> dict[str, Any]:
        """현재 비동기 재집계 진행 여부와 진동·초음파 최근 통계 갱신 시각을 반환한다."""
        vibe_meta = self.db.get_stat_meta("stat_meta", "updated_at")
        ultra_meta = self.db.get_stat_meta("ultra_stat_meta", "updated_at")
        rebuilding, target = self._rebuilding, self._rebuild_target
        if not rebuilding:
            # 다른 프로세스(웹/작업 분리 시)가 재집계 중인지: 잠금 보유 여부가 기준
            try:
                if self.db.named_lock_in_use(LOCK_REBUILD):
                    rebuilding = True
                    beat = self.db.get_beat("stats_rebuild") or {}
                    target = str((beat.get("detail") or {}).get("target") or "")
            except Exception as exc:  # noqa: BLE001
                logger.warning("stats rebuild lock check failed: %s", exc)
        return {
            "rebuilding": rebuilding,
            "rebuild_target": target,
            "vibration_updated_at": vibe_meta["value"] if vibe_meta else "",
            "ultrasonic_updated_at": ultra_meta["value"] if ultra_meta else "",
        }

    def start(self) -> None:
        """매시간 통계 스케줄러 데몬 스레드(`worker-stats`)를 시작한다."""
        if self._thread is not None and self._thread.is_alive():
            return
        self._stop.clear()
        self._thread = threading.Thread(target=self._loop, name="worker-stats", daemon=True)
        self._thread.start()
        logger.info("StatsWorker started (poll=%.1fs)", self.settings.stats_poll_s)

    def stop(self, timeout: float = 5.0) -> None:
        """중지 이벤트를 설정하고 데몬 스레드 종료를 최대 `timeout`초 대기한다."""
        self._stop.set()
        if self._thread is not None and self._thread.is_alive():
            self._thread.join(timeout=timeout)
        self._thread = None

    def _ensure_stat_profile(self) -> tuple[int, dict[str, Any]]:
        """활성 진동 통계 프로파일 `(profile_id, settings)`를 조회하고 없으면 기본 프로파일을 생성한다."""
        row = self.db.get_active_stat_profile()
        if row is not None:
            raw = row["settings"]
            settings_dict = json.loads(raw) if isinstance(raw, (str, bytes)) else dict(raw)
            return int(row["id"]), settings_dict
        default_s = default_stat_profile_settings(self.db)
        pid = self.db.create_stat_profile(default_s, note="초기 기본 진동 통계 기준 (HPF 10Hz · LPF 1000Hz)", activate=True)
        return pid, default_s

    # ---------------- 초음파 버킷 재계산 ----------------
    def update_ultrasonic(self, full_rebuild: bool = False) -> dict[str, Any]:
        """신규 안정구간 초음파 패킷이 속한 `(mac, hour)` 버킷을 전체 재계산해 `ultra_stat`에 UPSERT한다.

        `ultrasonic_db` 설정 해시가 변경되었거나 `full_rebuild=True`이면 기존 `ultra_stat`과 커서를 초기화하고
        전체 이력을 다시 집계한다.
        """
        with self._compute_guard(full_rebuild) as locked:
            if not locked:
                return {"skipped": "busy"}
            db_cfg = ultrasonic_db.load_config(self.db)
            cfg_hash = _ultra_config_hash(db_cfg)
            stored_hash_row = self.db.get_stat_meta("ultra_stat_meta", "config_hash")
            if not full_rebuild and stored_hash_row and stored_hash_row.get("value") and stored_hash_row["value"] != cfg_hash:
                full_rebuild = True

            if full_rebuild:
                with self.db.transaction() as cur:
                    cur.execute("DELETE FROM ultra_stat")
                    cur.execute("DELETE FROM worker_cursor WHERE cursor_key = %s", (ULTRA_CURSOR_KEY,))

            cursor_id = self.db.get_cursor(ULTRA_CURSOR_KEY)
            affected_buckets: set[tuple[str, str]] = set()
            max_id = cursor_id

            # 1) 커서 이후 안정구간 패킷에서 영향받은 (mac, hour) 버킷 추출
            while not self._stop.is_set():
                rows = self.db.fetch_stable_packets_after(
                    cursor_id=max_id,
                    stable_window_s=self.settings.stable_window_s,
                    limit=500,
                    sensor_types=("ULTRASONIC",),
                )
                if not rows:
                    break
                for r in rows:
                    max_id = max(max_id, int(r["id"]))
                    try:
                        h = format_hour_dt(r["received_at"])
                        affected_buckets.add((str(r["mac"]), h))
                    except ValueError:
                        continue
                if len(rows) < 500:
                    break

            # 2) 영향받은 각 (mac, hour) 버킷의 전체 패킷 재계산 후 UPSERT
            updated_buckets = 0
            for mac, hour_str in sorted(affected_buckets):
                if self._stop.is_set():
                    break
                start_s, end_s = _hour_range(hour_str)
                with self.db.cursor() as cur:
                    cur.execute(
                        """
                        SELECT id, mac, received_at, sensor_data_hex
                        FROM packet
                        WHERE mac = %s AND sensor_type = 'ULTRASONIC'
                          AND received_at >= %s AND received_at < %s
                        ORDER BY id ASC
                        """,
                        (mac, start_s, end_s),
                    )
                    bucket_rows = list(cur.fetchall())
                agg = aggregate_ultrasonic_hour_bucket(mac, hour_str, bucket_rows, db_cfg)
                if agg is None:
                    continue
                now_str = format_dt_ms()
                with self.db.transaction() as cur:
                    cur.execute(
                        """
                        INSERT INTO ultra_stat (
                            mac, hour, packet_count, overall_db, overall_db_max,
                            peak_db, peak_db_max, peak_khz,
                            band_low_db, band_mid_db, band_high_db,
                            floor_db, prominence_db, peak_hist,
                            first_at, last_at, first_id, through_id, computed_at
                        ) VALUES (
                            %s, %s, %s, %s, %s,
                            %s, %s, %s,
                            %s, %s, %s,
                            %s, %s, %s,
                            %s, %s, %s, %s, %s
                        )
                        ON DUPLICATE KEY UPDATE
                            packet_count = VALUES(packet_count),
                            overall_db = VALUES(overall_db),
                            overall_db_max = VALUES(overall_db_max),
                            peak_db = VALUES(peak_db),
                            peak_db_max = VALUES(peak_db_max),
                            peak_khz = VALUES(peak_khz),
                            band_low_db = VALUES(band_low_db),
                            band_mid_db = VALUES(band_mid_db),
                            band_high_db = VALUES(band_high_db),
                            floor_db = VALUES(floor_db),
                            prominence_db = VALUES(prominence_db),
                            peak_hist = VALUES(peak_hist),
                            first_at = VALUES(first_at),
                            last_at = VALUES(last_at),
                            first_id = VALUES(first_id),
                            through_id = VALUES(through_id),
                            computed_at = VALUES(computed_at)
                        """,
                        (
                            agg["mac"], agg["hour"], agg["packet_count"], agg["overall_db"], agg["overall_db_max"],
                            agg["peak_db"], agg["peak_db_max"], agg["peak_khz"],
                            agg["band_low_db"], agg["band_mid_db"], agg["band_high_db"],
                            agg["floor_db"], agg["prominence_db"], agg["peak_hist"],
                            agg["first_at"], agg["last_at"], agg["first_id"], agg["through_id"], now_str,
                        ),
                    )
                updated_buckets += 1

            if max_id > cursor_id:
                self.db.set_cursor(ULTRA_CURSOR_KEY, max_id)
            now_str = format_dt_ms()
            self.db.set_stat_meta("ultra_stat_meta", "config_hash", cfg_hash)
            self.db.set_stat_meta("ultra_stat_meta", "updated_at", now_str)
            return {
                "target": "ultrasonic",
                "full_rebuild": full_rebuild,
                "buckets_updated": updated_buckets,
                "through_id": max_id,
                "updated_at": now_str,
            }

    # ---------------- 진동 버킷 재계산 ----------------
    def update_vibration(self, full_rebuild: bool = False) -> dict[str, Any]:
        """활성 `stat_profile` 기준으로 영향받은 `(mac, sensor_type, hour)` 진동 버킷을 재계산해 `measurement`에 UPSERT한다.

        갱신된 장치의 `device.last_measurement_id` 캐시도 최신 `measurement.id`로 함께 동기화한다.
        """
        with self._compute_guard(full_rebuild) as locked:
            if not locked:
                return {"skipped": "busy"}
            profile_id, profile_settings = self._ensure_stat_profile()
            if full_rebuild:
                with self.db.transaction() as cur:
                    cur.execute("DELETE FROM measurement WHERE profile_id = %s", (profile_id,))
                    cur.execute("DELETE FROM worker_cursor WHERE cursor_key = %s", (VIBE_CURSOR_KEY,))

            cursor_id = self.db.get_cursor(VIBE_CURSOR_KEY)
            affected_buckets: set[tuple[str, str, str]] = set()
            max_id = cursor_id

            while not self._stop.is_set():
                rows = self.db.fetch_stable_packets_after(
                    cursor_id=max_id,
                    stable_window_s=self.settings.stable_window_s,
                    limit=500,
                    sensor_types=("ADXL", "PIEZO"),
                )
                if not rows:
                    break
                for r in rows:
                    max_id = max(max_id, int(r["id"]))
                    try:
                        h = format_hour_dt(r["received_at"])
                        affected_buckets.add((str(r["mac"]), str(r["sensor_type"]).upper(), h))
                    except ValueError:
                        continue
                if len(rows) < 500:
                    break

            updated_buckets = 0
            touched_macs: set[str] = set()
            for mac, stype, hour_str in sorted(affected_buckets):
                if self._stop.is_set():
                    break
                start_s, end_s = _hour_range(hour_str)
                with self.db.cursor() as cur:
                    cur.execute(
                        """
                        SELECT id, mac, received_at, sensor_type, axis, seq,
                               sample_rate, sample_count, sensor_data_hex, source, acq_status
                        FROM packet
                        WHERE mac = %s AND sensor_type = %s
                          AND received_at >= %s AND received_at < %s
                        ORDER BY id ASC
                        """,
                        (mac, stype, start_s, end_s),
                    )
                    bucket_rows = list(cur.fetchall())
                agg = aggregate_vibration_hour_bucket(profile_id, mac, stype, hour_str, bucket_rows, profile_settings)
                if agg is None:
                    continue
                now_str = format_dt_ms()
                with self.db.transaction() as cur:
                    cur.execute(
                        """
                        INSERT INTO measurement (
                            profile_id, mac, sensor_type, hour,
                            srss_mms, srss_mms_max, x_mms, y_mms, z_mms,
                            srss, rms, peak, set_count,
                            first_at, last_at, received_at, first_id, through_id,
                            g_per_lsb, sample_rate, sample_count, computed_at
                        ) VALUES (
                            %s, %s, %s, %s,
                            %s, %s, %s, %s, %s,
                            %s, %s, %s, %s,
                            %s, %s, %s, %s, %s,
                            %s, %s, %s, %s
                        )
                        ON DUPLICATE KEY UPDATE
                            srss_mms = VALUES(srss_mms),
                            srss_mms_max = VALUES(srss_mms_max),
                            x_mms = VALUES(x_mms),
                            y_mms = VALUES(y_mms),
                            z_mms = VALUES(z_mms),
                            srss = VALUES(srss),
                            rms = VALUES(rms),
                            peak = VALUES(peak),
                            set_count = VALUES(set_count),
                            first_at = VALUES(first_at),
                            last_at = VALUES(last_at),
                            received_at = VALUES(received_at),
                            first_id = VALUES(first_id),
                            through_id = VALUES(through_id),
                            g_per_lsb = VALUES(g_per_lsb),
                            sample_rate = VALUES(sample_rate),
                            sample_count = VALUES(sample_count),
                            computed_at = VALUES(computed_at)
                        """,
                        (
                            agg["profile_id"], agg["mac"], agg["sensor_type"], agg["hour"],
                            agg["srss_mms"], agg["srss_mms_max"], agg["x_mms"], agg["y_mms"], agg["z_mms"],
                            agg["srss"], agg["rms"], agg["peak"], agg["set_count"],
                            agg["first_at"], agg["last_at"], agg["received_at"], agg["first_id"], agg["through_id"],
                            agg["g_per_lsb"], agg["sample_rate"], agg["sample_count"], now_str,
                        ),
                    )
                updated_buckets += 1
                touched_macs.add(mac)

            # device.last_measurement_id 캐시 동기화
            for mac in touched_macs:
                with self.db.transaction() as cur:
                    cur.execute(
                        """
                        SELECT id FROM measurement
                        WHERE mac = %s AND profile_id = %s
                        ORDER BY last_at DESC, id DESC LIMIT 1
                        """,
                        (mac, profile_id),
                    )
                    latest_m = cur.fetchone()
                    if latest_m is not None:
                        cur.execute(
                            "UPDATE device SET last_measurement_id = %s WHERE mac = %s",
                            (int(latest_m["id"]), mac),
                        )

            if max_id > cursor_id:
                self.db.set_cursor(VIBE_CURSOR_KEY, max_id)
            now_str = format_dt_ms()
            self.db.set_stat_meta("stat_meta", "updated_at", now_str)
            return {
                "target": "vibration",
                "profile_id": profile_id,
                "full_rebuild": full_rebuild,
                "buckets_updated": updated_buckets,
                "through_id": max_id,
                "updated_at": now_str,
            }

    def trigger_rebuild_async(self, target: str = "all") -> bool:
        """지정 대상(`vibration`/`ultrasonic`/`all`)의 전체 재집계를 백그라운드 스레드로 1건 시작한다.

        이 프로세스나 다른 프로세스(웹/작업 분리 시)에서 이미 재집계 중이면 `False`(API에서 HTTP 409).
        단일 실행 판정은 DB 이름 잠금(`stats_rebuild`)이 기준이며, 잠금을 얻었는지 확인한 뒤 반환한다.
        """
        t = str(target or "all").strip().lower()
        if t not in ("vibration", "ultrasonic", "all"):
            raise ValueError("target은 vibration, ultrasonic, all 중 하나여야 합니다")
        with self._rebuild_lock:
            if self._rebuilding:
                return False
            self._rebuilding = True
            self._rebuild_target = t

        decided = threading.Event()
        outcome = {"started": False}

        def _run() -> None:
            got = False
            try:
                got = self.db.try_named_lock(LOCK_REBUILD, 0.0)
                outcome["started"] = got
                decided.set()
                if not got:
                    return
                self.rebuild_beat.beat("running", {"target": t}, force=True)
                if t in ("vibration", "all"):
                    self.update_vibration(full_rebuild=True)
                if t in ("ultrasonic", "all"):
                    self.update_ultrasonic(full_rebuild=True)
                self.rebuild_beat.beat("ok", {"target": t}, force=True)
            except Exception as exc:
                logger.exception("Stats rebuild(%s) failed: %s", t, exc)
                self.rebuild_beat.beat("error", {"target": t, "error": str(exc)[:200]}, force=True)
            finally:
                decided.set()
                if got:
                    self.db.release_named_lock(LOCK_REBUILD)
                # 재집계 스레드의 전용 DB 연결을 닫는다(스레드마다 연결이 남지 않게).
                close = getattr(self.db, "close_thread_conn", None)
                if callable(close):
                    close()
                with self._rebuild_lock:
                    self._rebuilding = False
                    self._rebuild_target = ""

        threading.Thread(target=_run, name=f"stats-rebuild-{t}", daemon=True).start()
        decided.wait(10.0)
        return bool(outcome["started"])

    def _loop(self) -> None:
        """기동 시 초기 증분 집계 후 `stats_poll_s` 주기로 정각 경과 및 초음파 설정 변경을 감시한다."""
        # 기동 시 초기 증분(또는 설정 변경 시 자동 재계산) 1회 수행
        self.heartbeat.beat("starting", force=True)
        try:
            self.update_vibration(full_rebuild=False)
            self.update_ultrasonic(full_rebuild=False)
        except Exception as exc:
            logger.warning("Initial stats update error: %s", exc)

        while not self._stop.wait(self.settings.stats_poll_s):
            try:
                hour_now = now_kst().strftime("%Y-%m-%d %H")
                v_meta = self.db.get_stat_meta("stat_meta", "updated_at")
                v_last = str(v_meta["value"]).replace("T", " ")[:13] if v_meta and v_meta.get("value") else ""
                if v_last < hour_now:
                    self.update_vibration(full_rebuild=False)

                u_meta = self.db.get_stat_meta("ultra_stat_meta", "updated_at")
                u_last = str(u_meta["value"]).replace("T", " ")[:13] if u_meta and u_meta.get("value") else ""
                db_cfg = ultrasonic_db.load_config(self.db)
                cfg_hash = _ultra_config_hash(db_cfg)
                stored_hash = self.db.get_stat_meta("ultra_stat_meta", "config_hash")
                hash_changed = stored_hash is None or str(stored_hash.get("value") or "") != cfg_hash
                if u_last < hour_now or hash_changed:
                    self.update_ultrasonic(full_rebuild=hash_changed)
                self.heartbeat.beat("ok", force=True)
            except Exception as exc:
                logger.warning("Hourly stats scheduler error: %s", exc)
                self.heartbeat.beat("error", {"error": str(exc)[:200]}, force=True)
