"""단일 쓰기 스레드 큐 기반 MariaDB 11 저장소 (보완사항 1.3 · 2.1 · 2.9 반영).

핵심 보장:
1. 모든 DB 쓰기(실시간 패킷, 스풀 재적재, CSV 가져오기, sensor_config, app_setting)는
   전용 워커 스레드 1개의 큐로 직렬화한다.
2. PyMySQL 연결마다 init_command="SET time_zone='+09:00'" 을 강제하고,
   STRICT_TRANS_TABLES 활성 여부를 검증한다.
3. 패킷 저장은 INSERT IGNORE 대신 INSERT ... ON DUPLICATE KEY UPDATE id = id 로
   중복만 무시하며, DB 장애(OperationalError/InterfaceError) 시 즉시 SpoolStore에
   fsync 저장한다.
4. DB 복구 시 새 실시간 패킷보다 먼저 대기 중인 스풀 파일을 시간순으로 재적재해
   패킷 유실 0건·중복 0건을 보장한다.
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

_DB_CONN_ERRORS = (
    pymysql.err.OperationalError,
    pymysql.err.InterfaceError,
    pymysql.err.InternalError,
    ConnectionError,
    TimeoutError,
    OSError,
)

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


def _connect_mariadb(settings: Settings, autocommit: bool = False) -> pymysql.connections.Connection:
    conn = pymysql.connect(
        host=settings.db_host,
        port=settings.db_port,
        user=settings.db_user,
        password=settings.db_password,
        database=settings.db_name,
        charset="utf8mb4",
        cursorclass=DictCursor,
        autocommit=autocommit,
        connect_timeout=5,
        read_timeout=15,
        write_timeout=15,
        init_command="SET time_zone='+09:00'",
    )
    return conn


def _normalize_packet_record(item: dict[str, Any], bucket_mode: str = "day") -> dict[str, Any]:
    """수신/스풀/CSV 패킷 dict를 MariaDB INSERT 직전 정규화 dict로 변환한다."""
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
    """MariaDB 단일 쓰기 스레드 큐 + 스풀 자동 재적재기."""

    def __init__(
        self,
        settings: Settings,
        spool: SpoolStore,
        on_log: Callable[[str, str, str], None] | None = None,
    ) -> None:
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

        self._thread = threading.Thread(target=self._writer_loop, name="db-single-writer", daemon=True)
        self._thread.start()

    def _emit_log(self, level: str, mac: str, text: str) -> None:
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
        with self._status_lock:
            return self._db_ok

    def stats(self) -> dict[str, Any]:
        with self._status_lock:
            return {
                "db_ok": self._db_ok,
                "strict_mode_ok": self._strict_mode_ok,
                "queue_size": self._queue.qsize(),
                "spool_pending_files": self.spool.pending_count(),
                "packets_saved": self._packets_saved,
                "packets_duplicates": self._packets_duplicates,
                "packets_spooled": self._packets_spooled,
                "spools_replayed": self._spools_replayed,
                "last_error": self._last_error,
            }

    # ---------------- 비동기/동기 쓰기 제출 (단일 큐 진입점) ----------------
    def submit_packet(self, item: dict[str, Any]) -> None:
        """실시간 MQTT 패킷을 단일 쓰기 큐에 넣는다. 큐가 가득 차면 즉시 스풀로 내린다."""
        record = _normalize_packet_record(item, bucket_mode=self.settings.dedup_bucket_mode)
        try:
            self._queue.put_nowait(("packet", record, None))
        except queue.Full:
            self.spool.append("packet", record)
            with self._status_lock:
                self._packets_spooled += 1
            self._emit_log("WARN", record["mac"], "DB 쓰기 큐 포화로 패킷을 스풀에 적재했습니다")

    def submit_sensor_config(self, mac: str, payload: dict[str, Any], action: str, only_if_changed: bool = False) -> None:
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
        """app_setting 저장을 단일 쓰기 큐로 직렬화한다."""
        fut: Future[Any] = Future()
        self._queue.put(("app_setting", {"key": str(key)[:64], "value": value}, fut))
        fut.result(timeout=timeout)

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
        """SIGTERM 등 종료 시 큐를 드레인(DB 불가 시 스풀 기록)하고 안전하게 닫는다."""
        self._stop_event.set()
        self._thread.join(timeout=timeout)
        with self._read_lock:
            self._close_read_conn()

    # ---------------- 읽기 전용 헬퍼 (별도 read 연결) ----------------
    def _close_read_conn(self) -> None:
        if self._read_conn is not None:
            try:
                self._read_conn.close()
            except Exception:
                pass
            self._read_conn = None

    def _ensure_read_conn(self) -> pymysql.connections.Connection:
        if self._read_conn is not None:
            try:
                self._read_conn.ping(reconnect=False)
                return self._read_conn
            except Exception:
                self._close_read_conn()
        self._read_conn = _connect_mariadb(self.settings, autocommit=True)
        return self._read_conn

    def get_setting(self, key: str) -> Any:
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

    def display_names(self) -> dict[str, str]:
        with self._read_lock:
            try:
                conn = self._ensure_read_conn()
                with conn.cursor() as cur:
                    cur.execute("SELECT mac, display_name FROM device WHERE TRIM(display_name) <> ''")
                    rows = cur.fetchall()
                return {str(r["mac"]): str(r["display_name"]) for r in rows}
            except Exception:
                self._close_read_conn()
                return {}

    def ping_db(self) -> bool:
        """외부 헬스체크(/health/ready)용 즉시 DB 확인."""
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
        if self._conn is not None:
            try:
                self._conn.close()
            except Exception:
                pass
            self._conn = None

    def _set_db_status(self, ok: bool, error: str = "") -> None:
        with self._status_lock:
            prev = self._db_ok
            self._db_ok = ok
            self._last_error = error
        if prev and not ok:
            self._emit_log("ERROR", "", f"MariaDB 연결 끊김 (스풀 모드로 전환): {error}")
        elif not prev and ok:
            self._emit_log("INFO", "", "MariaDB 연결 복구 완료")

    def _ensure_writer_conn(self, force: bool = False) -> bool:
        now = time.monotonic()
        if self._conn is not None:
            if now - self._last_health_check >= 3.0:
                self._last_health_check = now
                try:
                    self._conn.ping(reconnect=False)
                except Exception as exc:
                    self._close_writer_conn()
                    self._set_db_status(False, str(exc))
            if self._conn is not None:
                return True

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

    def _writer_loop(self) -> None:
        self._ensure_writer_conn(force=True)
        while not self._stop_event.is_set() or not self._queue.empty():
            now = time.monotonic()
            # 1) DB 연결 시도 & 대기 스풀 파일 우선 재적재
            if not self._ensure_writer_conn(force=False):
                pass
            elif (now - self._last_spool_attempt) >= self.settings.spool_replay_interval_s:
                self._last_spool_attempt = now
                self._replay_spools()

            # 2) 큐에서 다음 작업 가져오기
            try:
                op, data, fut = self._queue.get(timeout=0.2)
            except queue.Empty:
                continue

            try:
                if op == "sync":
                    if self._ensure_writer_conn(force=True):
                        self._replay_spools()
                    if fut is not None and not fut.done():
                        fut.set_result(True)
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
        """트랜잭션 내 단건 패킷 저장 + device 갱신. 신규 삽입이면 True, 중복 무시이면 False."""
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
        inserted = cur.rowcount == 1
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
        cur.execute(_NOTE_KIND_SQL, (rec["sensor_type"], rec["mac"], rec["sensor_type"]))
        return inserted

    def _upsert_sensor_config_tx(self, cur: Any, data: dict[str, Any]) -> bool:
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

    def _handle_packet(self, rec: dict[str, Any]) -> None:
        if not self._ensure_writer_conn(force=False):
            self.spool.append("packet", rec)
            with self._status_lock:
                self._packets_spooled += 1
            return

        assert self._conn is not None
        try:
            with self._conn.cursor() as cur:
                inserted = self._insert_packet_tx(cur, rec)
            self._conn.commit()
            with self._status_lock:
                if inserted:
                    self._packets_saved += 1
                else:
                    self._packets_duplicates += 1
        except _DB_CONN_ERRORS as exc:
            self._close_writer_conn()
            self._set_db_status(False, str(exc))
            self.spool.append("packet", rec)
            with self._status_lock:
                self._packets_spooled += 1
        except pymysql.err.MySQLError as exc:
            # STRICT_TRANS_TABLES 제약/데이터 오류: 조용히 버리지 않고 롤백 후 로그 + 스풀 보관
            try:
                self._conn.rollback()
            except Exception:
                self._close_writer_conn()
                self._set_db_status(False, str(exc))
            self._emit_log("ERROR", rec["mac"], f"패킷 DB 제약/데이터 오류(스풀 기록): {exc}")
            self.spool.append("packet_error", {"error": str(exc), "record": rec})

    def _handle_sensor_config(self, data: dict[str, Any]) -> None:
        if not self._ensure_writer_conn(force=False):
            self.spool.append("sensor_config", data)
            return
        assert self._conn is not None
        try:
            with self._conn.cursor() as cur:
                self._upsert_sensor_config_tx(cur, data)
            self._conn.commit()
        except _DB_CONN_ERRORS as exc:
            self._close_writer_conn()
            self._set_db_status(False, str(exc))
            self.spool.append("sensor_config", data)
        except pymysql.err.MySQLError as exc:
            try:
                self._conn.rollback()
            except Exception:
                self._close_writer_conn()
            self._emit_log("ERROR", data["mac"], f"sensor_config 저장 오류: {exc}")

    def _handle_app_setting(self, data: dict[str, Any], fut: Future[Any] | None) -> None:
        if not self._ensure_writer_conn(force=True):
            err = RuntimeError("MariaDB 연결 불가로 app_setting 저장 실패")
            if fut is not None and not fut.done():
                fut.set_exception(err)
            return
        assert self._conn is not None
        try:
            value_json = json.dumps(data["value"], ensure_ascii=False, separators=(",", ":"))
            with self._conn.cursor() as cur:
                cur.execute(
                    """
                    INSERT INTO app_setting (`key`, value)
                    VALUES (%s, %s)
                    ON DUPLICATE KEY UPDATE value = VALUES(value)
                    """,
                    (data["key"], value_json),
                )
            self._conn.commit()
            if fut is not None and not fut.done():
                fut.set_result(True)
        except Exception as exc:
            try:
                self._conn.rollback()
            except Exception:
                pass
            if isinstance(exc, _DB_CONN_ERRORS):
                self._close_writer_conn()
                self._set_db_status(False, str(exc))
            if fut is not None and not fut.done():
                fut.set_exception(exc)

    def _handle_csv_batch(self, data: dict[str, Any], fut: Future[Any] | None) -> None:
        if not self._ensure_writer_conn(force=True):
            err = RuntimeError("MariaDB 연결 불가로 CSV 배치 저장 실패")
            if fut is not None and not fut.done():
                fut.set_exception(err)
            return
        assert self._conn is not None
        groups: list[list[dict[str, Any]]] = data["groups"]
        began = time.perf_counter()
        saved = 0
        duplicates = 0
        try:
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
                        inserted = self._insert_packet_tx(cur, rec, set_key=set_key, set_no=number)
                        if inserted:
                            saved += 1
                        else:
                            duplicates += 1
            self._conn.commit()
            with self._status_lock:
                self._packets_saved += saved
                self._packets_duplicates += duplicates
            result = {
                "saved": saved,
                "duplicates": duplicates,
                "lock_ms": (time.perf_counter() - began) * 1000.0,
            }
            if fut is not None and not fut.done():
                fut.set_result(result)
        except Exception as exc:
            try:
                self._conn.rollback()
            except Exception:
                pass
            if isinstance(exc, _DB_CONN_ERRORS):
                self._close_writer_conn()
                self._set_db_status(False, str(exc))
            if fut is not None and not fut.done():
                fut.set_exception(exc)

    def _replay_spools(self) -> None:
        """대기 중인 스풀 파일을 시간순으로 MariaDB에 재적재한다. 파일 전체 커밋 후 삭제."""
        if self._conn is None:
            return
        self.spool.rotate()
        files = self.spool.list_pending_files()
        if not files:
            return
        for path in files:
            replayed_in_file = 0
            dup_in_file = 0
            try:
                with self._conn.cursor() as cur:
                    for _lineno, entry in self.spool.iter_records(path):
                        op = entry.get("op")
                        payload = entry.get("data") or {}
                        if op == "packet":
                            inserted = self._insert_packet_tx(cur, payload)
                            if inserted:
                                replayed_in_file += 1
                            else:
                                dup_in_file += 1
                        elif op == "sensor_config":
                            self._upsert_sensor_config_tx(cur, payload)
                        elif op == "packet_error":
                            # 데이터 오류로 격리된 패킷은 일반 재적재 대상이 아님 (로그만 남김)
                            continue
                self._conn.commit()
                self.spool.remove(path)
                with self._status_lock:
                    self._packets_saved += replayed_in_file
                    self._packets_duplicates += dup_in_file
                    self._spools_replayed += replayed_in_file
                self._emit_log(
                    "INFO",
                    "",
                    f"스풀 재적재 완료 {path.name}: 신규 {replayed_in_file}건, 중복무시 {dup_in_file}건",
                )
            except _DB_CONN_ERRORS as exc:
                try:
                    self._conn.rollback()
                except Exception:
                    pass
                self._close_writer_conn()
                self._set_db_status(False, str(exc))
                return
            except pymysql.err.MySQLError as exc:
                try:
                    self._conn.rollback()
                except Exception:
                    self._close_writer_conn()
                self._emit_log("ERROR", "", f"스풀 재적재 중 DB 오류({path.name}): {exc}")
                return
