"""단일 쓰기 스레드 큐 기반 MariaDB 11 저장소 모듈 

역할 및 책임:
1. 모든 DB 쓰기(실시간 패킷, 스풀 재적재, CSV 가져오기, `sensor_config`, `app_setting`)는
   전용 워커 스레드 1개의 큐(`db-single-writer`)로 직렬화해 경합과 교착을 방지한다.
2. PyMySQL 연결마다 `init_command="SET time_zone='+09:00'"`을 강제하고,
   `STRICT_TRANS_TABLES` 활성 여부를 검증·보정한다.
3. 패킷 저장은 `INSERT IGNORE` 대신 `INSERT ... ON DUPLICATE KEY UPDATE id = id`로
   중복만 무시한다. 실패는 두 가지로 분기한다.
   - 연결/일시 장애(연결 끊김, 권한·스키마 미적용, 잠금 대기, 읽기 전용 등): `SpoolStore`에 fsync 후 재시도.
   - 데이터 오류(CHECK 위반, 잘못된 날짜·JSON 등, 서버는 살아 있음): `quarantine/`에 격리 보존.
   MariaDB CHECK 위반(4025)·잘못된 값(1292)은 PyMySQL에서 OperationalError로 올라오므로
   예외 클래스가 아니라 오류 코드 + 연결 생존 확인(`ping`)으로 판정해 불량 레코드 1건이
   스풀 재적재를 영구히 막는 현상(poison pill)을 차단한다.
4. DB 복구 시 새 실시간 패킷보다 먼저 대기 중인 스풀 파일을 시간순으로 재적재해
   패킷 유실 0건·중복 0건을 보장한다. 불량 레코드가 섞인 파일은 `SAVEPOINT` 레코드 단위 재적재로 격리한다.
5. MQTT 콜백처럼 막히면 안 되는 호출자를 위해 `app_setting` 비동기 병합 저장(`submit_setting`)과
   별도 읽기 연결(`_read_conn`) 기반 TTL 표시 이름 캐시를 제공한다.

주요 연동 대상:
- MariaDB 11(`pymysql`, 테이블 `packet`, `device`, `sensor_config`, `app_setting`),
  `app.spool`(스풀/격리), `app.dedup`, `app.grouping`, `app.decode`, `app.config`,
  `app.ingestor_service`, `app.csv_importer`, `app.main`.
"""

from __future__ import annotations

import json
import logging
import queue
import threading
import time
from concurrent.futures import Future
from typing import Any, Callable

import pymysql
from pymysql.cursors import DictCursor

from app.config import Settings, normalize_received_at
from app.decode import normalize_mac, parse_float_or_none, parse_int_or_none, parse_sample_rate_int
from app.dedup import build_dedup_key
from app.grouping import assign_set_mariadb
from app.spool import SpoolStore

logger = logging.getLogger("sensor_ingestor.db_writer")

# 일시 트랜잭션 경합(연결 자체는 정상): 연결을 끊어 스풀로 넘기기 전에 롤백 후 같은 연결에서 짧게 재시도한다.
_RETRYABLE_TX_ERRNOS = frozenset({
    1020,  # ER_CHECKREAD (MariaDB 11.8 innodb_snapshot_isolation: device 행 동시 갱신 경합)
    1205,  # ER_LOCK_WAIT_TIMEOUT (잠금 대기 시간 초과)
    1213,  # ER_LOCK_DEADLOCK (교착 상태)
})
_TX_RETRY_MAX_ATTEMPTS = 4
_TX_RETRY_BASE_SLEEP_S = 0.025

# 서버는 응답하지만 "지금은 쓸 수 없는" 상태(데이터 자체의 문제가 아님) -> 격리하지 않고 스풀 재시도
_TRANSIENT_SERVER_ERRNOS = frozenset({
    1040,        # ER_CON_COUNT_ERROR (연결 수 초과)
    1044, 1045,  # 접근 거부 (계정·비밀번호 변경 직후 등)
    1049,        # ER_BAD_DB_ERROR
    1053,        # ER_SERVER_SHUTDOWN
    1142,        # 테이블 권한 없음
    1146,        # 테이블 없음 (Flyway 마이그레이션 전)
    1020,        # ER_CHECKREAD (재시도 한도 초과 시 스풀 안전망으로 보존)
    1205,        # 잠금 대기 시간 초과
    1213,        # 교착 상태
    1290, 1836,  # 읽기 전용 모드
    1927,        # 연결 강제 종료
    4031,        # 비활성 연결 서버 종료
})

_INSERT_PACKET_SQL = """
INSERT INTO packet (
    mac, received_at, gw_mac, sensor_type, axis, seq, tick, battery,
    sample_rate, sample_count, payload_bytes, sensor_data_hex,
    min_khz, interval_hz, freq_start_khz, freq_end_khz,
    set_key, set_no, source,
    acq_status, ap_ssid, ap_rssi, mcu_temp, rev,
    dedup_key
) VALUES (
    %s, %s, %s, %s, %s, %s, %s, %s,
    %s, %s, %s, %s,
    %s, %s, %s, %s,
    %s, %s, %s,
    %s, %s, %s, %s, %s,
    %s
)
ON DUPLICATE KEY UPDATE id = id
"""

_UPSERT_DEVICE_SQL = """
INSERT INTO device (
    mac, last_gw, last_battery, last_sensor, last_rssi, last_ssid, last_at
) VALUES (%s, %s, %s, %s, %s, %s, %s)
ON DUPLICATE KEY UPDATE
    last_gw      = IF(device.last_at IS NULL OR VALUES(last_at) >= device.last_at, VALUES(last_gw), device.last_gw),
    last_battery = IF(device.last_at IS NULL OR VALUES(last_at) >= device.last_at, VALUES(last_battery), device.last_battery),
    last_sensor  = IF(device.last_at IS NULL OR VALUES(last_at) >= device.last_at, VALUES(last_sensor), device.last_sensor),
    last_rssi    = IF(device.last_at IS NULL OR VALUES(last_at) >= device.last_at, VALUES(last_rssi), device.last_rssi),
    last_ssid    = IF(device.last_at IS NULL OR VALUES(last_at) >= device.last_at, VALUES(last_ssid), device.last_ssid),
    last_at      = IF(device.last_at IS NULL OR VALUES(last_at) >= device.last_at, VALUES(last_at), device.last_at)
"""

_NOTE_KIND_SQL = """
UPDATE device
SET kind_view = JSON_SET(
    CASE WHEN JSON_VALID(kind_view) THEN kind_view ELSE '{}' END,
    CONCAT('$.', %s),
    CASE WHEN NOT JSON_VALID(kind_view) OR JSON_LENGTH(kind_view) = 0 THEN TRUE ELSE FALSE END
)
WHERE mac = %s
  AND (NOT JSON_VALID(kind_view) OR JSON_CONTAINS_PATH(kind_view, 'one', CONCAT('$.', %s)) = 0)
"""


def _connect_mariadb(
    settings: Settings,
    autocommit: bool = False,
    connect_timeout: int = 5,
) -> pymysql.connections.Connection:
    """KST(`+09:00`) 세션 타임존과 UTF-8(utf8mb4)·DictCursor가 적용된 MariaDB 연결을 생성한다.

    Args:
        settings: DB 호스트/포트/계정 정보를 담은 `Settings`.
        autocommit: 쓰기 연결은 False(명시적 트랜잭션), 읽기 연결은 True.
        connect_timeout: TCP 접속 타임아웃(초).

    Returns:
        열린 PyMySQL `Connection` 객체.
    """
    conn = pymysql.connect(
        host=settings.db_host,
        port=settings.db_port,
        user=settings.db_user,
        password=settings.db_password,
        database=settings.db_name,
        charset="utf8mb4",
        cursorclass=DictCursor,
        autocommit=autocommit,
        connect_timeout=connect_timeout,
        read_timeout=15,
        write_timeout=15,
        init_command="SET time_zone='+09:00'",
    )
    return conn


def _normalize_packet_record(item: dict[str, Any], bucket_mode: str = "day") -> dict[str, Any]:
    """수신·스풀·CSV 패킷 dict를 MariaDB `packet` 테이블 스키마·길이 제약에 맞게 정규화한다.

    `dedup_key`가 비어 있으면 `build_dedup_key()`로 생성해 스풀 저장 시점부터 중복 키를 확정한다.

    Args:
        item: 원시 패킷 dict(`IngestorService` 또는 `csv_importer` 생성).
        bucket_mode: `dedup_key` KST 날짜 버킷 단위(`day`/`hour`/`minute`).

    Returns:
        `packet` INSERT 바인딩에 바로 사용할 수 있는 정규화 dict.
    """
    mac = normalize_mac(item.get("device") or item.get("mac") or "UNKNOWN") or "UNKNOWN"
    kind = str(item.get("kind") or item.get("sensor_type") or "").strip().upper()
    if kind == "ULTRASONIC":
        sensor_type = "ULTRASONIC"
        axis = "H"
    elif kind.startswith("ADXL"):
        sensor_type = "ADXL"
        axis = str(item.get("axis") or (kind.split("-")[-1] if "-" in kind else "")).strip().upper()
    else:
        sensor_type = "PIEZO"
        axis = str(item.get("axis") or "PIEZO").strip().upper()

    received_at = normalize_received_at(item.get("received_at"))
    seq = str(item.get("seq") if item.get("seq") is not None else "").strip()
    tick = str(item.get("tick") if item.get("tick") is not None else "").strip()
    source = str(item.get("source") or "").strip()
    sensor_hex = "".join(str(item.get("sensor_data") or item.get("sensor_data_hex") or "").split())
    meta = item.get("meta") or {}

    dedup_key = item.get("dedup_key")
    if not dedup_key:
        dedup_key = build_dedup_key(
            mac=mac,
            sensor_type=sensor_type,
            axis=axis,
            received_at=received_at,
            tick=tick,
            seq=seq,
            sensor_data_hex=sensor_hex,
            source=source,
            csv_file_hash=str(item.get("csv_file_hash") or ""),
            csv_lineno=int(item.get("csv_lineno") or 0),
            bucket_mode=bucket_mode,
        )

    sample_count = parse_int_or_none(item.get("num_samples") if "num_samples" in item else item.get("sample_count"))
    if sample_count is None and sensor_type == "ULTRASONIC":
        sample_count = 320

    return {
        "mac": mac[:32],
        "received_at": received_at,
        "gw_mac": normalize_mac(item.get("gw") if "gw" in item else item.get("gw_mac"))[:32],
        "sensor_type": sensor_type,
        "axis": axis[:16],
        "seq": seq[:32],
        "tick": tick[:32],
        "battery": str(item.get("battery") if item.get("battery") is not None else "").strip()[:32],
        "sample_rate": parse_sample_rate_int(item.get("sample_rate")),
        "sample_count": sample_count,
        "payload_bytes": parse_int_or_none(item.get("payload_bytes")) or 0,
        "sensor_data_hex": sensor_hex,
        "min_khz": parse_float_or_none(meta.get("minKhz") if meta else item.get("min_khz")),
        "interval_hz": parse_float_or_none(meta.get("intervalHz") if meta else item.get("interval_hz")),
        "freq_start_khz": parse_float_or_none(meta.get("freq_start_khz") if meta else item.get("freq_start_khz")),
        "freq_end_khz": parse_float_or_none(meta.get("freq_end_khz") if meta else item.get("freq_end_khz")),
        "source": source[:16],
        "acq_status": str(item.get("acq_status") or "").strip()[:32],
        "ap_ssid": str(item.get("ap_ssid") or "").strip()[:100],
        "ap_rssi": str(item.get("ap_rssi") or "").strip()[:32],
        "mcu_temp": str(item.get("mcu_temp") or "").strip()[:32],
        "rev": str(item.get("rev") or "").strip()[:32],
        "dedup_key": str(dedup_key)[:160],
    }


class DbWriter:
    """MariaDB 단일 쓰기 스레드 큐 + 장애 스풀링·자동 재적재 + 별도 읽기 연결 관리자."""

    def __init__(
        self,
        settings: Settings,
        spool: SpoolStore,
        on_log: Callable[[str, str, str], None] | None = None,
    ) -> None:
        """쓰기 큐, 상태 잠금, 표시 이름 캐시를 초기화하고 단일 쓰기 워커 스레드를 기동한다.

        Args:
            settings: DB 연결·큐·스풀 정책이 담긴 `Settings`.
            spool: DB 장애 및 데이터 오류 격리를 담당할 `SpoolStore`.
            on_log: DB 상태 변화/오류를 상위 서비스 로그 버퍼에 전달할 선택적 콜백 `(level, mac, text)`.

        Side Effects:
            데몬 스레드(`db-single-writer`)를 시작해 즉시 MariaDB 연결을 시도한다.
        """
        self.settings = settings
        self.spool = spool
        self._on_log = on_log
        self._queue: queue.Queue[tuple[str, dict[str, Any], Future[Any] | None]] = queue.Queue(
            maxsize=settings.db_queue_maxsize
        )
        self._stop_event = threading.Event()
        self._conn: pymysql.connections.Connection | None = None
        self._read_lock = threading.Lock()
        self._read_conn: pymysql.connections.Connection | None = None

        self._status_lock = threading.Lock()
        self._db_ok = False
        self._strict_mode_ok = False
        self._packets_saved = 0
        self._packets_duplicates = 0
        self._packets_spooled = 0
        self._spools_replayed = 0
        self._last_error = ""
        self._last_reconnect_attempt = 0.0
        self._last_health_check = 0.0
        self._last_spool_attempt = 0.0
        self._last_quarantine_prune: float | None = None

        # 비동기 app_setting (키별 최신 값만 유지)
        self._settings_lock = threading.Lock()
        self._deferred_settings: dict[str, Any] = {}

        # 표시 이름 캐시 (1초 폴링 state 응답이 DB 장애 중 연결 타임아웃에 묶이지 않도록)
        self._names_lock = threading.Lock()
        self._names_cache: dict[str, str] = {}
        self._names_at = 0.0

        self._thread = threading.Thread(target=self._writer_loop, name="db-single-writer", daemon=True)
        self._thread.start()

    def _emit_log(self, level: str, mac: str, text: str) -> None:
        """표준 로거로 출력하고 `on_log` 콜백이 등록되어 있으면 구조화 로그 버퍼에도 전달한다."""
        if level == "ERROR":
            logger.error("[%s] %s", mac or "-", text)
        elif level == "WARN":
            logger.warning("[%s] %s", mac or "-", text)
        else:
            logger.info("[%s] %s", mac or "-", text)
        if self._on_log is not None:
            try:
                self._on_log(level, mac, text)
            except Exception:
                pass

    # ---------------- 상태 조회 ----------------
    def is_db_ok(self) -> bool:
        """단일 쓰기 스레드가 추적 중인 현재 MariaDB 연결 정상 여부를 반환한다."""
        with self._status_lock:
            return self._db_ok

    def writer_alive(self) -> bool:
        """단일 DB 쓰기 워커 스레드의 생존 여부를 반환한다(`readinessProbe` 핵심 기준)."""
        return self._thread.is_alive()

    def stats(self) -> dict[str, Any]:
        """DB 연결 상태, 큐 적체량, 스풀/격리 파일·레코드 누적 카운터 스냅샷을 반환한다."""
        with self._settings_lock:
            deferred = len(self._deferred_settings)
        with self._status_lock:
            return {
                "db_ok": self._db_ok,
                "strict_mode_ok": self._strict_mode_ok,
                "writer_alive": self._thread.is_alive(),
                "queue_size": self._queue.qsize(),
                "spool_pending_files": self.spool.pending_count(),
                "packets_saved": self._packets_saved,
                "packets_duplicates": self._packets_duplicates,
                "packets_spooled": self._packets_spooled,
                "packets_quarantined": self.spool.quarantined_count(),
                "spools_replayed": self._spools_replayed,
                "deferred_settings": deferred,
                "last_error": self._last_error,
            }

    # ---------------- 비동기/동기 쓰기 제출 (단일 큐 진입점) ----------------
    def submit_packet(self, item: dict[str, Any]) -> None:
        """실시간 MQTT 패킷을 정규화해 단일 쓰기 큐에 논블로킹 제출한다.

        큐가 가득 찬 경우(DB 장시간 장애·폭주)에는 호출 스레드를 막지 않고 즉시 `SpoolStore`에 fsync한다.
        """
        record = _normalize_packet_record(item, bucket_mode=self.settings.dedup_bucket_mode)
        try:
            self._queue.put_nowait(("packet", record, None))
        except queue.Full:
            self.spool.append("packet", record)
            with self._status_lock:
                self._packets_spooled += 1
            self._emit_log("WARN", record["mac"], "DB 쓰기 큐 포화로 패킷을 스풀에 적재했습니다")

    def submit_sensor_config(self, mac: str, payload: dict[str, Any], action: str, only_if_changed: bool = False) -> None:
        """장비별 마지막 센서 설정(`sensor_config`) UPSERT 작업을 단일 쓰기 큐에 논블로킹 제출한다.

        큐 포화 시 유실을 막기 위해 디스크 스풀에 적재한다.

        Args:
            mac: 대상 장치 MAC.
            payload: 전송 또는 수신된 센서 설정 JSON dict.
            action: 이력 라벨(예: `'retain 수신'`, `'설정 적용'`, `'STOP -> normal'`).
            only_if_changed: True이면 DB의 기존 `payload`와 동일할 때 불필요한 UPDATE를 건너뛴다.
        """
        norm_mac = normalize_mac(mac)
        if not norm_mac:
            return
        data = {
            "mac": norm_mac[:32],
            "payload": payload,
            "action": str(action or "")[:80],
            "only_if_changed": bool(only_if_changed),
        }
        try:
            self._queue.put_nowait(("sensor_config", data, None))
        except queue.Full:
            self.spool.append("sensor_config", data)

    def save_setting(self, key: str, value: Any, timeout: float = 5.0) -> None:
        """app_setting 동기 저장(결과를 기다림). HTTP 요청 처리처럼 실패를 호출자에게 알려야 할 때 쓴다."""
        fut: Future[Any] = Future()
        self._queue.put(("app_setting", {"key": str(key)[:64], "value": value}, fut), timeout=timeout)
        fut.result(timeout=timeout)

    def submit_setting(self, key: str, value: Any) -> None:
        """app_setting 비동기 저장. 호출 스레드를 막지 않는다(MQTT 콜백 스레드 전용).

        같은 키는 최신 값만 남겨 묶어 쓴다. DB 장애 중이면 메모리에 두었다가 복구 즉시 기록하고,
        종료 때까지 기록하지 못하면 스풀에 남겨 다음 기동 후 재적재한다.
        """
        with self._settings_lock:
            self._deferred_settings[str(key)[:64]] = value
        try:
            self._queue.put_nowait(("flush_settings", {}, None))
        except queue.Full:
            pass  # 쓰기 루프가 매 주기 확인해 비운다

    def submit_csv_batch(self, groups: list[list[dict[str, Any]]], timeout: float = 60.0) -> dict[str, Any]:
        """CSV 가져오기 묶음을 단일 쓰기 큐로 보내고 결과를 기다린다."""
        prepared: list[list[dict[str, Any]]] = []
        for group in groups:
            rows = [_normalize_packet_record(item, bucket_mode=self.settings.dedup_bucket_mode) for item in group]
            if rows:
                prepared.append(rows)
        fut: Future[Any] = Future()
        self._queue.put(("csv_batch", {"groups": prepared}, fut))
        return fut.result(timeout=timeout)

    def flush(self, timeout: float = 10.0) -> bool:
        """현재까지 큐에 들어온 작업(및 가능한 스풀 재적재) 처리를 기다린다."""
        fut: Future[Any] = Future()
        self._queue.put(("sync", {}, fut))
        try:
            fut.result(timeout=timeout)
            return True
        except Exception:
            return False

    def shutdown(self, timeout: float = 10.0) -> None:
        """SIGTERM 등 종료 시 큐를 드레인(DB 불가 시 스풀 기록)하고 안전하게 닫는다.

        쓰기 스레드가 기한 안에 끝내지 못하면 큐에 남은 패킷·설정과 미기록 비동기 설정을
        스풀로 내려 다음 기동 시 재적재되게 한다.
        """
        self._stop_event.set()
        self._thread.join(timeout=timeout)

        leftover = 0
        while True:
            try:
                op, data, fut = self._queue.get_nowait()
            except queue.Empty:
                break
            try:
                if op in ("packet", "sensor_config"):
                    self.spool.append(op, data)
                    leftover += 1
                elif op == "csv_batch":
                    for rows in data.get("groups") or []:
                        for rec in rows:
                            rec["source"] = "csv"
                            self.spool.append("packet", rec)
                            leftover += 1
                if fut is not None and not fut.done():
                    fut.set_exception(RuntimeError("sensor-ingestor 종료 중"))
            finally:
                self._queue.task_done()

        with self._settings_lock:
            pending = dict(self._deferred_settings)
            self._deferred_settings.clear()
        for key, value in pending.items():
            self.spool.append("app_setting", {"key": key, "value": value})
            leftover += 1

        if leftover:
            logger.warning("종료 시 미처리 작업 %d건을 스풀에 보존했습니다", leftover)
        with self._read_lock:
            self._close_read_conn()

    # ---------------- 읽기 전용 헬퍼 (별도 read 연결) ----------------
    def _close_read_conn(self) -> None:
        """읽기 전용 MariaDB 연결을 안전하게 닫고 참조를 비운다."""
        if self._read_conn is not None:
            try:
                self._read_conn.close()
            except Exception:
                pass
            self._read_conn = None

    def _ensure_read_conn(self) -> pymysql.connections.Connection:
        """유효한 읽기 전용 MariaDB 연결(`autocommit=True`)을 확보한다(끊어졌으면 재연결)."""
        if self._read_conn is not None:
            try:
                self._read_conn.ping(reconnect=False)
                return self._read_conn
            except Exception:
                self._close_read_conn()
        self._read_conn = _connect_mariadb(self.settings, autocommit=True, connect_timeout=3)
        return self._read_conn

    def get_setting(self, key: str) -> Any:
        """`app_setting` 테이블에서 지정 키의 JSON 값을 읽어 파싱해 반환한다(없으면 None)."""
        with self._read_lock:
            try:
                conn = self._ensure_read_conn()
                with conn.cursor() as cur:
                    cur.execute("SELECT value FROM app_setting WHERE `key` = %s", (key,))
                    row = cur.fetchone()
                if row is None:
                    return None
                raw = row["value"]
                return json.loads(raw) if isinstance(raw, (str, bytes)) else raw
            except Exception:
                self._close_read_conn()
                raise

    def display_names(self, ttl_s: float = 10.0) -> dict[str, str]:
        """장비 MAC -> 사용자 표시 이름 맵을 반환한다.

        1초 폴링되는 `/state` 응답이 DB 장애 시 연결 타임아웃에 묶이지 않도록 TTL 캐시를 사용하고,
        DB 비정상 상태(`is_db_ok() == False`)에서는 DB 조회를 생략하고 마지막 캐시를 돌려준다.
        """
        now = time.monotonic()
        with self._names_lock:
            fresh = self._names_at > 0 and (now - self._names_at) < ttl_s
            if fresh or not self.is_db_ok():
                return dict(self._names_cache)
            self._names_at = now  # 실패해도 TTL 동안 재시도하지 않는다
        with self._read_lock:
            try:
                conn = self._ensure_read_conn()
                with conn.cursor() as cur:
                    cur.execute("SELECT mac, display_name FROM device WHERE TRIM(display_name) <> ''")
                    rows = cur.fetchall()
                names = {str(r["mac"]): str(r["display_name"]) for r in rows}
            except Exception:
                self._close_read_conn()
                with self._names_lock:
                    return dict(self._names_cache)
        with self._names_lock:
            self._names_cache = names
            return dict(names)

    def ping_db(self) -> bool:
        """읽기 연결로 `SELECT 1`을 실행해 MariaDB 즉시 응답 여부를 확인한다."""
        with self._read_lock:
            try:
                conn = self._ensure_read_conn()
                with conn.cursor() as cur:
                    cur.execute("SELECT 1")
                return True
            except Exception:
                self._close_read_conn()
                return False

    # ---------------- 단일 쓰기 스레드 내부 ----------------
    def _close_writer_conn(self) -> None:
        """단일 쓰기 스레드 전용 MariaDB 연결을 닫고 참조를 초기화한다."""
        if self._conn is not None:
            try:
                self._conn.close()
            except Exception:
                pass
            self._conn = None

    def _set_db_status(self, ok: bool, error: str = "") -> None:
        """DB 연결 상태 플래그를 갱신하고 정상 <-> 끊김 상태 전이 시에만 로그를 남긴다."""
        with self._status_lock:
            prev = self._db_ok
            self._db_ok = ok
            self._last_error = error
        if prev and not ok:
            self._emit_log("ERROR", "", f"MariaDB 연결 끊김 (스풀 모드로 전환): {error}")
        elif not prev and ok:
            self._emit_log("INFO", "", "MariaDB 연결 복구 완료")

    def _ping_writer(self) -> bool:
        """쓰기 연결에 재연결 없는 `ping(reconnect=False)`을 보내 서버 생존 여부를 확인한다."""
        if self._conn is None:
            return False
        try:
            self._conn.ping(reconnect=False)
            return True
        except Exception:
            return False

    def _is_connection_error(self, exc: BaseException) -> bool:
        """DB 예외가 연결/일시 장애(True -> 스풀 재시도)인지 데이터 오류(False -> 격리)인지 판별한다.

        PyMySQL은 서버 오류 코드 중 매핑되지 않은 것(예: MariaDB CHECK 위반 4025, 잘못된 날짜 1292)을
        OperationalError로 올린다. 그래서 예외 클래스가 아니라 오류 코드로 나누고,
        애매한 서버 오류는 연결이 살아 있는지 `ping`으로 확인해 판정한다.
        """
        if isinstance(exc, pymysql.err.InterfaceError):
            return True
        if isinstance(exc, pymysql.err.MySQLError):
            code = exc.args[0] if exc.args and isinstance(exc.args[0], int) else None
            if code is None or code < 1000 or 2000 <= code < 3000:
                return True  # 클라이언트/프로토콜 오류(CR_* 2000번대 포함)
            if code in _TRANSIENT_SERVER_ERRNOS:
                return True
            return not self._ping_writer()
        return isinstance(exc, (ConnectionError, TimeoutError, OSError))

    def _settle_failure(self, exc: BaseException) -> bool:
        """쓰기 실패 직후 연결을 정리한다. 연결/일시 장애면 True(연결 닫음), 데이터 오류면 False(롤백만)."""
        conn_err = self._is_connection_error(exc)
        if not conn_err and self._conn is not None:
            try:
                self._conn.rollback()
            except Exception:
                conn_err = True
        if conn_err:
            self._close_writer_conn()
            self._set_db_status(False, str(exc))
        return conn_err

    def _ensure_writer_conn(self, force: bool = False) -> bool:
        """쓰기 스레드 전용 MariaDB 연결을 확보하고 3초 주기 헬스 체크 및 `STRICT_TRANS_TABLES`를 보장한다.

        Args:
            force: True이면 1초 재연결 쿨다운을 무시하고 즉시 연결을 시도한다.

        Returns:
            쓰기 가능한 DB 연결이 준비되었으면 True, 아니면 False.
        """
        now = time.monotonic()
        if self._conn is not None:
            # 3초마다 ping으로 유휴 연결 단절을 선제 감지
            if now - self._last_health_check >= 3.0:
                self._last_health_check = now
                try:
                    self._conn.ping(reconnect=False)
                except Exception as exc:
                    self._close_writer_conn()
                    self._set_db_status(False, str(exc))
            if self._conn is not None:
                return True

        # DB 장애 중 과도한 TCP 재연결 시도를 막기 위해 기본 1초 백오프 적용
        if not force and (now - self._last_reconnect_attempt) < 1.0:
            return False
        self._last_reconnect_attempt = now
        try:
            conn = _connect_mariadb(self.settings, autocommit=False)
            with conn.cursor() as cur:
                cur.execute("SELECT @@sql_mode AS m, @@session.time_zone AS tz")
                row = cur.fetchone() or {}
                sql_mode = str(row.get("m") or "")
                tz = str(row.get("tz") or "")
                strict_ok = "STRICT_TRANS_TABLES" in sql_mode or "STRICT_ALL_TABLES" in sql_mode
                # STRICT 모드가 꺼져 있으면 잘못된 값의 묵시적 절단을 막기 위해 세션에 강제 활성화
                if not strict_ok:
                    cur.execute("SET SESSION sql_mode = CONCAT(@@sql_mode, ',STRICT_TRANS_TABLES')")
                    strict_ok = True
                logger.info("MariaDB writer connected (tz=%s, strict=%s)", tz, strict_ok)
            conn.commit()
            self._conn = conn
            self._last_health_check = now
            with self._status_lock:
                self._strict_mode_ok = strict_ok
            self._set_db_status(True)
            return True
        except Exception as exc:
            self._close_writer_conn()
            self._set_db_status(False, str(exc))
            return False

    def _has_deferred_settings(self) -> bool:
        """메모리에 미기록 비동기 `app_setting` 대기 항목이 있는지 반환한다."""
        with self._settings_lock:
            return bool(self._deferred_settings)

    def _prune_quarantine(self) -> None:
        """`QUARANTINE_RETENTION_DAYS`가 지난 날짜 격리 파일을 지우고 지운 파일을 로그로 남긴다."""
        try:
            removed = self.spool.prune_quarantine(self.settings.quarantine_retention_days)
        except Exception as exc:  # 정리 실패가 쓰기 루프를 멈추면 안 된다
            logger.warning("quarantine prune failed: %s", exc)
            return
        if removed:
            self._emit_log("INFO", "", f"보관 기간({self.settings.quarantine_retention_days}일)이 지난 격리 파일 {len(removed)}개 삭제: {', '.join(removed)}")

    def _writer_loop(self) -> None:
        """단일 DB 쓰기 워커 스레드 메인 루프: 연결 유지 -> 스풀 우선 재적재 -> 큐 작업 순차 처리."""
        self._ensure_writer_conn(force=True)
        while not self._stop_event.is_set() or not self._queue.empty():
            now = time.monotonic()
            # 0) 기동 직후와 이후 1시간마다 보관 일수가 지난 격리 파일 정리(DB 연결과 무관)
            if self._last_quarantine_prune is None or (now - self._last_quarantine_prune) >= 3600.0:
                self._last_quarantine_prune = now
                self._prune_quarantine()
            # 1) DB 연결 시도 & 대기 스풀 파일 우선 재적재 & 미기록 비동기 설정 반영
            if self._ensure_writer_conn(force=False):
                if (now - self._last_spool_attempt) >= self.settings.spool_replay_interval_s:
                    self._last_spool_attempt = now
                    self._replay_spools()
                if self._conn is not None and self._has_deferred_settings():
                    self._flush_deferred_settings()

            # 2) 큐에서 다음 작업 가져오기
            try:
                op, data, fut = self._queue.get(timeout=0.2)
            except queue.Empty:
                continue

            try:
                if op == "sync":
                    if self._ensure_writer_conn(force=True):
                        self._replay_spools()
                        if self._conn is not None:
                            self._flush_deferred_settings()
                    if fut is not None and not fut.done():
                        fut.set_result(True)
                    continue

                if op == "flush_settings":
                    if self._ensure_writer_conn(force=False):
                        self._flush_deferred_settings()
                    continue

                # 쓰기 직전에 스풀이 쌓여 있고 DB가 복구되었다면 스풀을 먼저 재적재해 시간순 유지
                if self._ensure_writer_conn(force=False) and self.spool.pending_count() > 0:
                    self._replay_spools()

                if op == "packet":
                    self._handle_packet(data)
                elif op == "sensor_config":
                    self._handle_sensor_config(data)
                elif op == "app_setting":
                    self._handle_app_setting(data, fut)
                elif op == "csv_batch":
                    self._handle_csv_batch(data, fut)
            except Exception as exc:
                logger.exception("Unhandled writer error on op=%s", op)
                if fut is not None and not fut.done():
                    fut.set_exception(exc)
            finally:
                self._queue.task_done()

        self._close_writer_conn()

    def _insert_packet_tx(self, cur: Any, rec: dict[str, Any], set_key: str | None = None, set_no: int | None = None) -> bool:
        """활성 트랜잭션 내에서 패킷 1건을 삽입하고 `device` 최신 상태 및 `kind_view`를 갱신한다.

        Args:
            cur: 활성 MariaDB 커서.
            rec: `_normalize_packet_record()` 결과 dict.
            set_key: CSV 배치 등 호출자가 미리 계산한 `set_key`(None이면 `assign_set_mariadb`로 산출).
            set_no: 호출자가 미리 계산한 `set_no`.

        Returns:
            신규 패킷 삽입이면 True(`rowcount == 1`), `dedup_key` 중복 무시이면 False.
        """
        if set_key is None or set_no is None:
            set_key, set_no = assign_set_mariadb(cur, rec["mac"], rec["seq"], rec["sensor_type"], rec["axis"])

        cur.execute(
            _INSERT_PACKET_SQL,
            (
                rec["mac"],
                rec["received_at"],
                rec["gw_mac"],
                rec["sensor_type"],
                rec["axis"],
                rec["seq"],
                rec["tick"],
                rec["battery"],
                rec["sample_rate"],
                rec["sample_count"],
                rec["payload_bytes"],
                rec["sensor_data_hex"],
                rec["min_khz"],
                rec["interval_hz"],
                rec["freq_start_khz"],
                rec["freq_end_khz"],
                set_key[:80],
                set_no,
                rec["source"],
                rec["acq_status"],
                rec["ap_ssid"],
                rec["ap_rssi"],
                rec["mcu_temp"],
                rec["rev"],
                rec["dedup_key"],
            ),
        )
        # ON DUPLICATE KEY UPDATE id = id 에서 신규 삽입은 rowcount=1, 기존 행 무시는 rowcount=0
        inserted = cur.rowcount == 1
        # device 테이블은 received_at이 기존 last_at 이상일 때만 최신 상태 필드를 갱신(과거 CSV가 최신 상태 덮어쓰기 방지)
        cur.execute(
            _UPSERT_DEVICE_SQL,
            (
                rec["mac"],
                rec["gw_mac"],
                rec["battery"],
                rec["sensor_type"],
                rec["ap_rssi"],
                rec["ap_ssid"],
                rec["received_at"],
            ),
        )
        # 처음 관측된 센서 종류를 device.kind_view JSON에 자동 등록(첫 센서 종류만 기본 표시 True)
        cur.execute(_NOTE_KIND_SQL, (rec["sensor_type"], rec["mac"], rec["sensor_type"]))
        return inserted

    def _upsert_sensor_config_tx(self, cur: Any, data: dict[str, Any]) -> bool:
        """트랜잭션 내에서 `device` 존재를 보장한 뒤 `sensor_config`를 UPSERT한다.

        `only_if_changed=True`이고 기존 저장된 `payload`와 동일하면 쓰기를 생략하고 False를 반환한다.
        """
        mac = data["mac"]
        payload = data["payload"]
        action = data["action"]
        only_if_changed = bool(data.get("only_if_changed", False))
        payload_text = json.dumps(payload, ensure_ascii=False, separators=(",", ":"))

        if only_if_changed:
            cur.execute("SELECT payload FROM sensor_config WHERE mac = %s", (mac,))
            row = cur.fetchone()
            if row is not None:
                try:
                    existing = json.loads(row["payload"]) if isinstance(row["payload"], (str, bytes)) else row["payload"]
                    if existing == payload:
                        return False
                except Exception:
                    if str(row["payload"]) == payload_text:
                        return False

        # sensor_config.mac 외래키 제약을 충족하기 위해 device 행을 먼저 멱등 보장
        cur.execute(
            "INSERT INTO device (mac) VALUES (%s) ON DUPLICATE KEY UPDATE mac = mac",
            (mac,),
        )
        cur.execute(
            """
            INSERT INTO sensor_config (mac, action, payload)
            VALUES (%s, %s, %s)
            ON DUPLICATE KEY UPDATE
                action = VALUES(action),
                payload = VALUES(payload)
            """,
            (mac, action, payload_text),
        )
        return True

    def _upsert_setting_tx(self, cur: Any, key: str, value: Any) -> None:
        """트랜잭션 내에서 `app_setting` 키-값(JSON 직렬화)을 UPSERT한다."""
        value_json = json.dumps(value, ensure_ascii=False, separators=(",", ":"))
        cur.execute(
            """
            INSERT INTO app_setting (`key`, value)
            VALUES (%s, %s)
            ON DUPLICATE KEY UPDATE value = VALUES(value)
            """,
            (str(key)[:64], value_json),
        )

    @staticmethod
    def _is_retryable_tx_conflict(exc: BaseException) -> int | None:
        """일시 트랜잭션 경합(1020/1205/1213)이면 오류 코드를, 아니면 None을 반환한다."""
        if isinstance(exc, pymysql.err.MySQLError):
            code = exc.args[0] if exc.args and isinstance(exc.args[0], int) else None
            if code in _RETRYABLE_TX_ERRNOS:
                return code
        return None

    def _run_tx_with_retry(
        self,
        work: Callable[[Any], Any],
        *,
        max_attempts: int = _TX_RETRY_MAX_ATTEMPTS,
        base_sleep_s: float = _TX_RETRY_BASE_SLEEP_S,
    ) -> Any:
        """활성 연결에서 단일 트랜잭션을 실행·커밋하되, 1020/1205/1213 경합은 연결을 유지한 채 짧게 재시도한다.

        `sensor-ingestor`의 `device` UPSERT와 `AutoInferJob`의 `device.last_auto_infer_id` UPDATE가
        같은 행에 겹칠 때 발생하는 MariaDB `ER_CHECKREAD(1020)`로 불필요한 연결 단절·디스크 스풀이
        반복되는 것을 방지한다. 최대 재시도 후에도 실패하면 예외를 그대로 올려 기존 스풀 안전망으로 넘긴다.
        """
        assert self._conn is not None
        attempts = max(1, max_attempts)
        for attempt in range(1, attempts + 1):
            try:
                with self._conn.cursor() as cur:
                    result = work(cur)
                self._conn.commit()
                return result
            except Exception as exc:
                code = self._is_retryable_tx_conflict(exc)
                if code is None or attempt >= attempts:
                    raise
                self._conn.rollback()
                logger.debug(
                    "MariaDB 트랜잭션 경합(code=%s), 연결 유지 재시도 %d/%d",
                    code,
                    attempt,
                    attempts,
                )
                if base_sleep_s > 0:
                    time.sleep(base_sleep_s * attempt)

    def _handle_packet(self, rec: dict[str, Any]) -> None:
        """단건 실시간 패킷을 DB에 커밋하고, 연결 장애면 스풀 적재·데이터 오류면 격리 보관한다."""
        if not self._ensure_writer_conn(force=False):
            self.spool.append("packet", rec)
            with self._status_lock:
                self._packets_spooled += 1
            return

        assert self._conn is not None
        try:
            inserted = self._run_tx_with_retry(lambda cur: self._insert_packet_tx(cur, rec))
            with self._status_lock:
                if inserted:
                    self._packets_saved += 1
                else:
                    self._packets_duplicates += 1
        except Exception as exc:
            if self._settle_failure(exc):
                self.spool.append("packet", rec)
                with self._status_lock:
                    self._packets_spooled += 1
            else:
                # STRICT 제약/데이터 오류: 조용히 버리지 않고 격리 보관 + 로그
                self.spool.quarantine("packet", rec, str(exc))
                self._emit_log("ERROR", rec["mac"], f"패킷 DB 데이터 오류(quarantine 격리 보관): {exc}")

    def _handle_sensor_config(self, data: dict[str, Any]) -> None:
        """단건 `sensor_config`를 DB에 커밋하고, 연결 장애면 스풀·데이터 오류면 격리 보관한다."""
        if not self._ensure_writer_conn(force=False):
            self.spool.append("sensor_config", data)
            return
        assert self._conn is not None
        try:
            self._run_tx_with_retry(lambda cur: self._upsert_sensor_config_tx(cur, data))
        except Exception as exc:
            if self._settle_failure(exc):
                self.spool.append("sensor_config", data)
            else:
                self.spool.quarantine("sensor_config", data, str(exc))
                self._emit_log("ERROR", data["mac"], f"sensor_config 저장 오류(quarantine 격리 보관): {exc}")

    def _handle_app_setting(self, data: dict[str, Any], fut: Future[Any] | None) -> None:
        """동기 `save_setting()` 요청을 DB에 커밋하고 호출자 `Future`에 성공/예외를 전달한다."""
        if not self._ensure_writer_conn(force=False):
            err = RuntimeError("MariaDB 연결 불가로 app_setting 저장 실패")
            if fut is not None and not fut.done():
                fut.set_exception(err)
            return
        assert self._conn is not None
        try:
            self._run_tx_with_retry(lambda cur: self._upsert_setting_tx(cur, data["key"], data["value"]))
            if fut is not None and not fut.done():
                fut.set_result(True)
        except Exception as exc:
            self._settle_failure(exc)
            if fut is not None and not fut.done():
                fut.set_exception(exc)

    def _flush_deferred_settings(self) -> None:
        """메모리에 누적된 비동기 `app_setting` 최신 값들을 한 트랜잭션으로 일괄 DB 기록한다.

        연결 장애 시 미기록 값을 되돌려 다음 복구 시 재시도하고, 데이터 오류 시 `quarantine/`에 격리한다.
        """
        with self._settings_lock:
            pending = dict(self._deferred_settings)
            self._deferred_settings.clear()
        if not pending:
            return
        if self._conn is None:
            self._restore_deferred(pending)
            return
        try:
            def _write_all(cur: Any) -> None:
                for key, value in pending.items():
                    self._upsert_setting_tx(cur, key, value)

            self._run_tx_with_retry(_write_all)
        except Exception as exc:
            if self._settle_failure(exc):
                self._restore_deferred(pending)
            else:
                for key, value in pending.items():
                    self.spool.quarantine("app_setting", {"key": key, "value": value}, str(exc))
                self._emit_log("ERROR", "", f"app_setting 비동기 저장 오류(quarantine 격리 보관): {exc}")

    def _restore_deferred(self, pending: dict[str, Any]) -> None:
        """기록 실패한 설정을 되돌려 놓는다. 그 사이 들어온 더 새 값이 있으면 그것을 유지한다."""
        with self._settings_lock:
            for key, value in pending.items():
                self._deferred_settings.setdefault(key, value)

    def _write_csv_groups(self, groups: list[list[dict[str, Any]]], careful: bool) -> dict[str, int]:
        """CSV 묶음을 한 트랜잭션으로 쓴다. careful=True면 레코드마다 SAVEPOINT로 불량 레코드만 걸러낸다."""
        assert self._conn is not None
        counts = {"saved": 0, "duplicates": 0, "rejected": 0}
        rejected: list[tuple[dict[str, Any], str]] = []
        numbers: dict[tuple[str, str], int] = {}
        with self._conn.cursor() as cur:
            for rows in groups:
                if not rows:
                    continue
                mac, sensor_type = rows[0]["mac"], rows[0]["sensor_type"]
                if (mac, sensor_type) not in numbers:
                    cur.execute(
                        "SELECT set_no FROM packet "
                        "WHERE mac = %s AND sensor_type = %s AND source = 'csv' "
                        "ORDER BY id DESC LIMIT 1",
                        (mac, sensor_type),
                    )
                    row = cur.fetchone()
                    numbers[(mac, sensor_type)] = int(row["set_no"] or 0) if row is not None else 0
                numbers[(mac, sensor_type)] += 1
                number = numbers[(mac, sensor_type)]
                set_key = f"CSV|{sensor_type}|{mac}|{number}"
                for rec in rows:
                    rec["source"] = "csv"
                    if careful:
                        cur.execute("SAVEPOINT sp_rec")
                    try:
                        inserted = self._insert_packet_tx(cur, rec, set_key=set_key, set_no=number)
                    except Exception as exc:
                        if not careful or self._is_connection_error(exc):
                            raise
                        cur.execute("ROLLBACK TO SAVEPOINT sp_rec")
                        rejected.append((rec, str(exc)))
                        continue
                    if careful:
                        cur.execute("RELEASE SAVEPOINT sp_rec")
                    counts["saved" if inserted else "duplicates"] += 1
        self._conn.commit()
        for rec, err in rejected:
            self.spool.quarantine("csv_packet", rec, err)
        counts["rejected"] = len(rejected)
        return counts

    def _handle_csv_batch(self, data: dict[str, Any], fut: Future[Any] | None) -> None:
        """CSV 청크 배치를 DB에 저장한다. 데이터 오류 시 `careful=True`(SAVEPOINT)로 재시도해 불량 행만 격리한다."""
        if not self._ensure_writer_conn(force=True):
            err = RuntimeError("MariaDB 연결 불가로 CSV 배치 저장 실패")
            if fut is not None and not fut.done():
                fut.set_exception(err)
            return
        groups: list[list[dict[str, Any]]] = data["groups"]
        began = time.perf_counter()
        try:
            try:
                # 1차 고속 경로: 레코드별 SAVEPOINT 오버헤드 없이 배치 전체를 한 트랜잭션으로 커밋
                counts = self._write_csv_groups(groups, careful=False)
            except Exception as exc:
                if self._settle_failure(exc):
                    raise
                # 데이터 오류: 묶음 전체 롤백 후 레코드 단위로 다시 써서 불량 레코드만 격리
                counts = self._write_csv_groups(groups, careful=True)
            with self._status_lock:
                self._packets_saved += counts["saved"]
                self._packets_duplicates += counts["duplicates"]
            result = {
                "saved": counts["saved"],
                "duplicates": counts["duplicates"],
                "rejected": counts["rejected"],
                "lock_ms": (time.perf_counter() - began) * 1000.0,
            }
            if fut is not None and not fut.done():
                fut.set_result(result)
        except Exception as exc:
            if self._conn is not None:
                self._settle_failure(exc)
            if fut is not None and not fut.done():
                fut.set_exception(exc)

    def _apply_spool_op(self, cur: Any, op: str, payload: dict[str, Any]) -> str:
        """스풀 레코드 1건의 `op` 종류(`packet`, `sensor_config`, `app_setting`)에 맞춰 DB 쓰기를 실행한다."""
        if op == "packet":
            return "saved" if self._insert_packet_tx(cur, payload) else "duplicates"
        if op == "sensor_config":
            self._upsert_sensor_config_tx(cur, payload)
        elif op == "app_setting":
            self._upsert_setting_tx(cur, payload["key"], payload["value"])
        return ""

    def _replay_file(self, path: Any, careful: bool) -> dict[str, int]:
        """스풀 파일 1개를 한 트랜잭션으로 재적재한다. `careful=True`면 레코드마다 SAVEPOINT로 불량 레코드만 격리."""
        assert self._conn is not None
        counts = {"saved": 0, "duplicates": 0, "quarantined": 0}
        to_quarantine: list[tuple[str, dict[str, Any], str]] = []
        with self._conn.cursor() as cur:
            for _lineno, entry in self.spool.iter_records(path):
                op = str(entry.get("op") or "")
                payload = entry.get("data") or {}
                if op == "packet_error":
                    # 이전 버전이 스풀에 남긴 데이터 오류 레코드: 삭제되지 않도록 quarantine 으로 옮긴다
                    record = payload.get("record") if isinstance(payload.get("record"), dict) else payload
                    to_quarantine.append(("packet", record, str(payload.get("error") or "")))
                    continue
                if careful:
                    cur.execute("SAVEPOINT sp_rec")
                try:
                    kind = self._apply_spool_op(cur, op, payload)
                except Exception as exc:
                    if not careful or self._is_connection_error(exc):
                        raise
                    cur.execute("ROLLBACK TO SAVEPOINT sp_rec")
                    to_quarantine.append((op, payload, str(exc)))
                    continue
                if careful:
                    cur.execute("RELEASE SAVEPOINT sp_rec")
                if kind:
                    counts[kind] += 1
        self._conn.commit()
        for op, payload, err in to_quarantine:
            self.spool.quarantine(op, payload, err)
        counts["quarantined"] = len(to_quarantine)
        return counts

    def _replay_spools(self) -> None:
        """대기 중인 스풀 파일을 시간순으로 MariaDB에 재적재하고, 파일 전체 커밋 후 삭제한다."""
        if self._conn is None:
            return
        # 현재 활성 파일을 회전(freeze)해 재적재 도중 새 append와 삭제 경합이 나지 않도록 분리
        self.spool.rotate()
        files = self.spool.list_pending_files(include_active=False)
        for path in files:
            try:
                try:
                    counts = self._replay_file(path, careful=False)
                except Exception as exc:
                    if self._settle_failure(exc):
                        return
                    # 불량 레코드(CHECK 위반 등)가 섞인 파일은 SAVEPOINT 단위로 정상 행만 살리고 불량 행 격리
                    self._emit_log("WARN", "", f"스풀 {path.name}에 불량 레코드가 있어 레코드 단위로 다시 적재합니다: {exc}")
                    counts = self._replay_file(path, careful=True)
            except Exception as exc:
                if self._conn is not None:
                    self._settle_failure(exc)
                self._emit_log("ERROR", "", f"스풀 재적재 실패({path.name}), 다음 주기에 재시도: {exc}")
                return
            self.spool.remove(path)
            with self._status_lock:
                self._packets_saved += counts["saved"]
                self._packets_duplicates += counts["duplicates"]
                self._spools_replayed += counts["saved"]
            note = f", 격리 {counts['quarantined']}건" if counts["quarantined"] else ""
            self._emit_log(
                "WARN" if counts["quarantined"] else "INFO",
                "",
                f"스풀 재적재 완료 {path.name}: 신규 {counts['saved']}건, 중복무시 {counts['duplicates']}건{note}",
            )
