"""MariaDB 11 스레드 안전 저장소 (PyMySQL, KST +09:00 세션 강제)."""

from __future__ import annotations

import json
import logging
import threading
from contextlib import contextmanager
from datetime import datetime, timedelta
from typing import Any, Iterator

import pymysql
from pymysql.cursors import DictCursor

from app.config import Settings, format_dt_ms

logger = logging.getLogger("sensor_compute_ai.db")


def _connect(settings: Settings, autocommit: bool = False) -> pymysql.connections.Connection:
    return pymysql.connect(
        host=settings.db_host,
        port=settings.db_port,
        user=settings.db_user,
        password=settings.db_password,
        database=settings.db_name,
        charset="utf8mb4",
        cursorclass=DictCursor,
        autocommit=autocommit,
        connect_timeout=5,
        read_timeout=30,
        write_timeout=30,
        init_command="SET time_zone='+09:00'",
    )


def _json_loads(val: Any, default: Any) -> Any:
    if val is None:
        return default
    if isinstance(val, (dict, list)):
        return val
    try:
        return json.loads(val)
    except (TypeError, ValueError):
        return default


class Database:
    """스레드 로컬 PyMySQL 연결을 관리하는 MariaDB 11 데이터 접근 계층."""

    def __init__(self, settings: Settings) -> None:
        self.settings = settings
        self._local = threading.local()

    def _get_conn(self) -> pymysql.connections.Connection:
        conn: pymysql.connections.Connection | None = getattr(self._local, "conn", None)
        if conn is not None:
            try:
                conn.ping(reconnect=False)
                return conn
            except Exception:
                try:
                    conn.close()
                except Exception:
                    pass
                self._local.conn = None
        conn = _connect(self.settings, autocommit=False)
        self._local.conn = conn
        return conn

    def close_thread_conn(self) -> None:
        conn: pymysql.connections.Connection | None = getattr(self._local, "conn", None)
        if conn is not None:
            try:
                conn.close()
            except Exception:
                pass
            self._local.conn = None

    @contextmanager
    def transaction(self) -> Iterator[Any]:
        conn = self._get_conn()
        try:
            with conn.cursor() as cur:
                yield cur
            conn.commit()
        except Exception:
            try:
                conn.rollback()
            except Exception:
                self.close_thread_conn()
            raise

    @contextmanager
    def cursor(self) -> Iterator[Any]:
        conn = self._get_conn()
        try:
            with conn.cursor() as cur:
                yield cur
            conn.commit()
        except Exception:
            try:
                conn.rollback()
            except Exception:
                self.close_thread_conn()
            raise

    def ping(self) -> bool:
        try:
            with self.cursor() as cur:
                cur.execute("SELECT 1")
            return True
        except Exception:
            self.close_thread_conn()
            return False

    # ---------------- app_setting ----------------
    def get_setting(self, key: str, default: Any = None) -> Any:
        with self.cursor() as cur:
            cur.execute("SELECT value FROM app_setting WHERE `key` = %s", (key,))
            row = cur.fetchone()
        if row is None:
            return default
        return _json_loads(row["value"], default)

    def save_setting(self, key: str, value: Any) -> None:
        text = json.dumps(value, ensure_ascii=False, separators=(",", ":"))
        with self.transaction() as cur:
            cur.execute(
                """
                INSERT INTO app_setting (`key`, value)
                VALUES (%s, %s)
                ON DUPLICATE KEY UPDATE value = VALUES(value)
                """,
                (key, text),
            )

    # ---------------- packet 조회 ----------------
    def fetch_packets_by_ids(self, packet_ids: list[int]) -> list[dict[str, Any]]:
        clean = [int(pid) for pid in packet_ids]
        if not clean:
            return []
        marks = ",".join(["%s"] * len(clean))
        with self.cursor() as cur:
            cur.execute(
                f"""
                SELECT id, mac, received_at, inserted_at, gw_mac, sensor_type, axis, seq, tick,
                       battery, sample_rate, sample_count, payload_bytes, sensor_data_hex,
                       min_khz, interval_hz, freq_start_khz, freq_end_khz,
                       set_key, set_no, source, acq_status, ap_ssid, ap_rssi, mcu_temp, rev
                FROM packet
                WHERE id IN ({marks})
                ORDER BY received_at ASC, id ASC
                """,
                clean,
            )
            return list(cur.fetchall())

    def fetch_packet_by_id(self, packet_id: int) -> dict[str, Any] | None:
        rows = self.fetch_packets_by_ids([int(packet_id)])
        return rows[0] if rows else None

    # ---------------- srss_limit ----------------
    def get_srss_limit_row(self, mac: str) -> dict[str, Any] | None:
        key = str(mac or "").strip().upper().replace(":", "").replace("-", "")
        if not key:
            return None
        with self.cursor() as cur:
            cur.execute(
                "SELECT mac, limit_mm_s, good_mm_s, caution_mm_s FROM srss_limit WHERE mac = %s",
                (key,),
            )
            return cur.fetchone()

    # ---------------- worker_cursor ----------------
    def get_cursor(self, cursor_key: str) -> int:
        with self.cursor() as cur:
            cur.execute("SELECT through_id FROM worker_cursor WHERE cursor_key = %s", (cursor_key,))
            row = cur.fetchone()
        return int(row["through_id"]) if row is not None else 0

    def set_cursor(self, cursor_key: str, through_id: int) -> None:
        with self.transaction() as cur:
            cur.execute(
                """
                INSERT INTO worker_cursor (cursor_key, through_id)
                VALUES (%s, %s)
                ON DUPLICATE KEY UPDATE through_id = GREATEST(through_id, VALUES(through_id))
                """,
                (cursor_key, int(through_id)),
            )

    def reset_cursors_with_prefix(self, prefix: str) -> None:
        with self.transaction() as cur:
            cur.execute("DELETE FROM worker_cursor WHERE cursor_key LIKE %s", (f"{prefix}%",))

    # ---------------- ai_model / ai_infer ----------------
    def get_ai_model(self, model_id: int) -> dict[str, Any] | None:
        with self.cursor() as cur:
            cur.execute("SELECT * FROM ai_model WHERE id = %s", (int(model_id),))
            return cur.fetchone()

    def get_default_ai_model(self) -> dict[str, Any] | None:
        with self.cursor() as cur:
            cur.execute("SELECT * FROM ai_model WHERE file_key = 'default' LIMIT 1")
            return cur.fetchone()

    def list_all_model_file_keys(self) -> list[str]:
        with self.cursor() as cur:
            cur.execute("SELECT file_key FROM ai_model")
            return [str(r["file_key"]) for r in cur.fetchall() if r.get("file_key")]

    def fail_orphan_training_models(self) -> list[dict[str, Any]]:
        """기동 시 고아 training 행을 failed로 정리하고 정리된 행 목록을 반환한다."""
        with self.transaction() as cur:
            cur.execute("SELECT id, file_key, name FROM ai_model WHERE status = 'training'")
            rows = list(cur.fetchall())
            if rows:
                cur.execute(
                    "UPDATE ai_model SET status = 'failed', error = '서버 재시작으로 학습이 중단됨' "
                    "WHERE status = 'training'"
                )
        return rows

    def mark_ai_model_ready(
        self,
        model_id: int,
        *,
        sample_count: int,
        score_min: float,
        score_max: float,
        score_mean: float,
        threshold: float,
        train_scores: list[float],
        train_seconds: float,
    ) -> None:
        now = format_dt_ms()
        scores_json = json.dumps([round(float(s), 8) for s in train_scores], separators=(",", ":"))
        with self.transaction() as cur:
            cur.execute(
                """
                UPDATE ai_model
                SET sample_count = %s,
                    score_min = %s,
                    score_max = %s,
                    score_mean = %s,
                    threshold = %s,
                    train_scores = %s,
                    train_seconds = %s,
                    status = 'ready',
                    error = '',
                    trained_at = %s
                WHERE id = %s AND status = 'training'
                """,
                (
                    int(sample_count),
                    float(score_min),
                    float(score_max),
                    float(score_mean),
                    float(threshold),
                    scores_json,
                    float(train_seconds),
                    now,
                    int(model_id),
                ),
            )

    def mark_ai_model_failed(self, model_id: int, error: str, train_seconds: float | None = None) -> None:
        with self.transaction() as cur:
            cur.execute(
                """
                UPDATE ai_model
                SET status = 'failed',
                    error = %s,
                    train_seconds = COALESCE(%s, train_seconds)
                WHERE id = %s AND status = 'training'
                """,
                (str(error or "학습 실패")[:2000], train_seconds, int(model_id)),
            )

    def mark_ai_model_canceled(self, model_id: int, reason: str = "사용자에 의해 학습이 취소됨") -> None:
        with self.transaction() as cur:
            cur.execute(
                """
                UPDATE ai_model
                SET status = 'canceled',
                    error = %s
                WHERE id = %s AND status = 'training'
                """,
                (str(reason)[:2000], int(model_id)),
            )

    def insert_ai_infer(
        self,
        *,
        packet_id: int | None,
        model_id: int | None,
        model_name: str,
        mac: str,
        source: str,
        score: float,
        threshold: float | None,
        anomaly: bool,
        created_by: int | None = None,
    ) -> int:
        norm_mac = str(mac or "").strip().upper()
        with self.transaction() as cur:
            cur.execute(
                """
                INSERT INTO ai_infer (
                    packet_id, model_id, model_name, mac, source, score, threshold, anomaly, created_by
                ) VALUES (%s, %s, %s, %s, %s, %s, %s, %s, %s)
                """,
                (
                    packet_id,
                    model_id,
                    str(model_name or "")[:64],
                    norm_mac[:32],
                    source,
                    float(score),
                    None if threshold is None else float(threshold),
                    bool(anomaly),
                    created_by,
                ),
            )
            infer_id = int(cur.lastrowid)
            if source == "auto":
                cur.execute(
                    "UPDATE device SET last_auto_infer_id = %s WHERE mac = %s",
                    (infer_id, norm_mac),
                )
        return infer_id

    def get_device_for_auto_infer(self, mac: str) -> dict[str, Any] | None:
        with self.cursor() as cur:
            cur.execute(
                "SELECT mac, display_name, auto_infer_enabled, active_model_id FROM device WHERE mac = %s",
                (str(mac or "").strip().upper(),),
            )
            return cur.fetchone()

    def fetch_stable_packets_after(
        self,
        cursor_id: int,
        stable_window_s: int,
        limit: int = 20,
        sensor_types: tuple[str, ...] | None = None,
    ) -> list[dict[str, Any]]:
        """커서 이후 inserted_at이 3초 안정구간을 지난 패킷을 id 오름차순으로 조회한다."""
        where = ["id > %s"]
        args: list[Any] = [int(cursor_id)]
        if stable_window_s > 0:
            where.append("inserted_at < DATE_SUB(NOW(3), INTERVAL %s SECOND)")
            args.append(int(stable_window_s))
        if sensor_types:
            marks = ",".join(["%s"] * len(sensor_types))
            where.append(f"sensor_type IN ({marks})")
            args.extend(sensor_types)
        args.append(int(limit))
        with self.cursor() as cur:
            cur.execute(
                f"""
                SELECT id, mac, received_at, inserted_at, sensor_type, axis, seq,
                       sample_rate, sample_count, sensor_data_hex, source
                FROM packet
                WHERE {' AND '.join(where)}
                ORDER BY id ASC
                LIMIT %s
                """,
                args,
            )
            return list(cur.fetchall())

    # ---------------- 보관 삭제 배치 (단일 테이블 DELETE, 보완사항 1.2) ----------------
    def delete_expired_packets_batch(self, retention_days: int, limit: int = 1000) -> int:
        if retention_days <= 0:
            return 0
        with self.transaction() as cur:
            cur.execute(
                """
                DELETE FROM packet
                WHERE received_at < DATE_SUB(NOW(3), INTERVAL %s DAY)
                  AND NOT EXISTS (SELECT 1 FROM ai_model_packet amp WHERE amp.packet_id = packet.id)
                ORDER BY id ASC
                LIMIT %s
                """,
                (int(retention_days), int(limit)),
            )
            return int(cur.rowcount)

    # ---------------- stat_profile / measurement / ultra_stat 메타 ----------------
    def get_active_stat_profile(self) -> dict[str, Any] | None:
        active = self.get_setting("stat_profile_active") or {}
        profile_id = int(active.get("id") or 0) if isinstance(active, dict) else 0
        with self.cursor() as cur:
            if profile_id > 0:
                cur.execute("SELECT * FROM stat_profile WHERE id = %s", (profile_id,))
                row = cur.fetchone()
                if row is not None:
                    return row
            cur.execute("SELECT * FROM stat_profile ORDER BY id DESC LIMIT 1")
            return cur.fetchone()

    def create_stat_profile(self, settings_dict: dict[str, Any], note: str = "", activate: bool = True) -> int:
        text = json.dumps(settings_dict, ensure_ascii=False, sort_keys=True, separators=(",", ":"))
        with self.transaction() as cur:
            cur.execute(
                "INSERT INTO stat_profile (settings, note) VALUES (%s, %s)",
                (text, str(note or "")[:200]),
            )
            pid = int(cur.lastrowid)
            if activate:
                cur.execute(
                    """
                    INSERT INTO app_setting (`key`, value)
                    VALUES ('stat_profile_active', %s)
                    ON DUPLICATE KEY UPDATE value = VALUES(value)
                    """,
                    (json.dumps({"id": pid}),),
                )
        return pid

    def set_stat_meta(self, table: str, key: str, value: str) -> None:
        if table not in ("stat_meta", "ultra_stat_meta"):
            raise ValueError(f"invalid meta table: {table}")
        with self.transaction() as cur:
            cur.execute(
                f"""
                INSERT INTO {table} (`key`, value)
                VALUES (%s, %s)
                ON DUPLICATE KEY UPDATE value = VALUES(value)
                """,
                (key, str(value)),
            )

    def get_stat_meta(self, table: str, key: str) -> dict[str, Any] | None:
        if table not in ("stat_meta", "ultra_stat_meta"):
            raise ValueError(f"invalid meta table: {table}")
        with self.cursor() as cur:
            cur.execute(f"SELECT `key`, value, updated_at FROM {table} WHERE `key` = %s", (key,))
            return cur.fetchone()

    # ---------------- site_watch 상태 기록 ----------------
    def record_site_states(
        self,
        sensors: list[dict[str, Any]],
        now_dt: datetime,
        keep_days: int = 180,
    ) -> list[dict[str, Any]]:
        now_str = format_dt_ms(now_dt)
        cutoff_str = format_dt_ms(now_dt - timedelta(days=keep_days))
        events: list[dict[str, Any]] = []
        with self.transaction() as cur:
            cur.execute("SELECT mac, state, link, alarm, since FROM site_state")
            current = {str(r["mac"]): r for r in cur.fetchall()}

            for item in sensors:
                mac = str(item["mac"]).strip().upper()
                state = str(item["state"])
                link = str(item.get("link") or "")
                alarm = str(item.get("alarm") or "")
                before = current.get(mac)

                if before is None:
                    cur.execute(
                        """
                        INSERT INTO site_state (mac, state, link, alarm, since, checked_at)
                        VALUES (%s, %s, %s, %s, %s, %s)
                        """,
                        (mac, state, link, alarm, now_str, now_str),
                    )
                    continue

                prev_state = str(before["state"])
                if {prev_state, state} == {"ok", "good"}:
                    cur.execute(
                        "UPDATE site_state SET state = %s, link = %s, alarm = %s, checked_at = %s WHERE mac = %s",
                        (state, link, alarm, now_str, mac),
                    )
                    continue

                if prev_state == state:
                    cur.execute(
                        "UPDATE site_state SET link = %s, alarm = %s, checked_at = %s WHERE mac = %s",
                        (link, alarm, now_str, mac),
                    )
                    continue

                cur.execute(
                    """
                    UPDATE site_state
                    SET state = %s, link = %s, alarm = %s, since = %s, checked_at = %s
                    WHERE mac = %s
                    """,
                    (state, link, alarm, now_str, now_str, mac),
                )
                cur.execute(
                    """
                    INSERT INTO site_state_history (mac, prev_state, state, link, alarm, changed_at)
                    VALUES (%s, %s, %s, %s, %s, %s)
                    """,
                    (mac, prev_state, state, link, alarm, now_str),
                )
                events.append(
                    {
                        "id": int(cur.lastrowid),
                        "mac": mac,
                        "name": str(item.get("name") or ""),
                        "kind": str(item.get("kind") or ""),
                        "prev_state": prev_state,
                        "state": state,
                        "link": link,
                        "alarm": alarm,
                        "changed_at": now_str,
                    }
                )

            cur.execute("DELETE FROM site_state_history WHERE changed_at < %s", (cutoff_str,))
        return events
