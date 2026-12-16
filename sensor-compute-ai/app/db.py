"""MariaDB 11 스레드 안전 데이터 접근 계층(PyMySQL, KST +09:00 세션 강제).

역할 및 책임:
- 스레드 로컬(`threading.local`) 커넥션 재사용 및 ping 기반 자동 재연결, 트랜잭션 커밋/롤백 컨텍스트 매니저를 제공한다.
- `app_setting`, `packet`, `srss_limit`, `worker_cursor`, `ai_model`, `ai_infer`, `device`,
  `stat_profile`, `stat_meta`/`ultra_stat_meta`, `site_state`/`site_state_history` 테이블 CRUD 및 배치를 담당한다.
- 모든 세션은 `SET time_zone='+09:00'`으로 초기화하여 KST 기준 `NOW(3)`·`DATETIME(3)` 일관성을 보장한다.

주요 연동 대상:
- MariaDB 11(PyMySQL DictCursor), `app.config.Settings`, `app.main`, `app.vibration_service`,
  `app.ai.ai_service`, `app.workers.*`.
"""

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
    """`Settings` 기반으로 KST(+09:00) 세션이 강제된 PyMySQL DictCursor 연결을 생성한다."""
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
    """DB JSON 문자열(또는 이미 역직렬화된 dict/list)을 안전하게 파싱한다(실패 시 `default`)."""
    if val is None:
        return default
    if isinstance(val, (dict, list)):
        return val
    try:
        return json.loads(val)
    except (TypeError, ValueError):
        return default


class Database:
    """스레드 로컬 PyMySQL 연결을 관리하는 MariaDB 11 데이터 접근 계층.

    멀티스레드 FastAPI 요청 및 백그라운드 워커 4종이 커넥션을 안전하게 분리 사용할 수 있도록
    스레드당 1개의 커넥션을 유지하고, 끊긴 커넥션은 ping 검사 후 자동 재생성한다.
    """

    def __init__(self, settings: Settings) -> None:
        """MariaDB 접속 설정을 저장하고 스레드 로컬 스토리지를 초기화한다."""
        self.settings = settings
        self._local = threading.local()

    def _get_conn(self) -> pymysql.connections.Connection:
        """현재 스레드의 유효한 DB 연결을 반환한다(비정상/미생성 시 신규 연결 생성)."""
        conn: pymysql.connections.Connection | None = getattr(self._local, "conn", None)
        if conn is not None:
            try:
                # 커넥션 생존 여부를 경량 ping으로 확인하고 끊겼으면 닫고 새로 연다.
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
        """현재 스레드에 캐시된 DB 연결을 명시적으로 종료하고 참조를 제거한다."""
        conn: pymysql.connections.Connection | None = getattr(self._local, "conn", None)
        if conn is not None:
            try:
                conn.close()
            except Exception:
                pass
            self._local.conn = None

    @contextmanager
    def transaction(self) -> Iterator[Any]:
        """쓰기 작업용 트랜잭션 커서 컨텍스트 매니저(정상 종료 시 commit, 예외 시 rollback)."""
        conn = self._get_conn()
        try:
            with conn.cursor() as cur:
                yield cur
            conn.commit()
        except Exception:
            try:
                conn.rollback()
            except Exception:
                # 롤백 자체가 실패하면 커넥션이 오염된 것으로 간주하고 폐기한다.
                self.close_thread_conn()
            raise

    @contextmanager
    def cursor(self) -> Iterator[Any]:
        """조회 작업용 커서 컨텍스트 매니저(스냅샷 갱신을 위해 종료 시 commit 수행)."""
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
        """`SELECT 1`로 DB 연결 정상 여부를 점검한다(`/health/ready` 프로브용)."""
        try:
            with self.cursor() as cur:
                cur.execute("SELECT 1")
            return True
        except Exception:
            self.close_thread_conn()
            return False

    # ---------------- app_setting ----------------
    def get_setting(self, key: str, default: Any = None) -> Any:
        """`app_setting` 테이블에서 키에 해당하는 JSON 설정값을 읽어 파싱한다."""
        with self.cursor() as cur:
            cur.execute("SELECT value FROM app_setting WHERE `key` = %s", (key,))
            row = cur.fetchone()
        if row is None:
            return default
        return _json_loads(row["value"], default)

    def save_setting(self, key: str, value: Any) -> None:
        """`app_setting` 테이블에 키-값(JSON 직렬화)을 UPSERT한다."""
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

    # ---------------- worker_heartbeat / 프로세스 간 이름 잠금 ----------------
    def beat(self, name: str, interval_s: float, status: str = "ok", detail: Any = None, host: str = "") -> None:
        """작업 생존 신호를 `worker_heartbeat`에 UPSERT한다(시각은 DB 시계 `NOW(3)`)."""
        text = None if detail is None else json.dumps(detail, ensure_ascii=False, separators=(",", ":"), default=str)
        with self.transaction() as cur:
            cur.execute(
                """
                INSERT INTO worker_heartbeat (name, beat_at, interval_s, status, detail, host)
                VALUES (%s, NOW(3), %s, %s, %s, %s)
                ON DUPLICATE KEY UPDATE beat_at = NOW(3), interval_s = VALUES(interval_s),
                    status = VALUES(status), detail = VALUES(detail), host = VALUES(host)
                """,
                (name, max(1, int(round(interval_s))), status[:20], text, host[:64]),
            )

    def get_beat(self, name: str) -> dict[str, Any] | None:
        """`worker_heartbeat` 1행과 DB 기준 경과 초(`age_s`)를 읽는다."""
        with self.cursor() as cur:
            cur.execute(
                """
                SELECT name, beat_at, interval_s, status, detail, host,
                       TIMESTAMPDIFF(MICROSECOND, beat_at, NOW(3)) / 1000000 AS age_s
                FROM worker_heartbeat WHERE name = %s
                """,
                (name,),
            )
            row = cur.fetchone()
        if row is None:
            return None
        row["detail"] = _json_loads(row.get("detail"), None)
        return row

    def _lock_name(self, name: str) -> str:
        # GET_LOCK 이름은 서버 전역이므로 DB 이름으로 구분한다(최대 64자).
        return f"{self.settings.db_name}.{name}"[:64]

    def try_named_lock(self, name: str, timeout_s: float = 0.0) -> bool:
        """현재 스레드 연결로 MariaDB 이름 잠금(`GET_LOCK`)을 시도한다. 연결이 끊기면 잠금도 자동 해제된다."""
        with self.cursor() as cur:
            cur.execute("SELECT GET_LOCK(%s, %s) AS got", (self._lock_name(name), max(0.0, float(timeout_s))))
            row = cur.fetchone()
        return bool(row and row.get("got") == 1)

    def release_named_lock(self, name: str) -> None:
        """현재 스레드 연결이 가진 이름 잠금을 푼다(실패는 무시: 연결 종료 시 자동 해제)."""
        try:
            with self.cursor() as cur:
                cur.execute("SELECT RELEASE_LOCK(%s)", (self._lock_name(name),))
        except Exception:
            pass

    def named_lock_in_use(self, name: str) -> bool:
        """어느 프로세스든 이름 잠금을 쥐고 있으면 True."""
        with self.cursor() as cur:
            cur.execute("SELECT IS_USED_LOCK(%s) AS holder", (self._lock_name(name),))
            row = cur.fetchone()
        return bool(row and row.get("holder"))

    # ---------------- packet 조회 ----------------
    def fetch_packets_by_ids(self, packet_ids: list[int]) -> list[dict[str, Any]]:
        """지정한 `packet.id` 목록에 해당하는 패킷 행을 수신 시각(`received_at`, `id`) 오름차순으로 조회한다."""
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
        """단일 `packet.id`로 패킷 1건을 조회한다(없으면 `None`)."""
        rows = self.fetch_packets_by_ids([int(packet_id)])
        return rows[0] if rows else None

    # ---------------- srss_limit ----------------
    def get_srss_limit_row(self, mac: str) -> dict[str, Any] | None:
        """장치 MAC(구분자 제거·대문자 정규화)의 ISO 20816-3 SRSS 한계 설정(`srss_limit`)을 조회한다."""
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
        """`worker_cursor` 테이블에서 워커별 마지막 처리 패킷 ID(`through_id`)를 조회한다(없으면 0)."""
        with self.cursor() as cur:
            cur.execute("SELECT through_id FROM worker_cursor WHERE cursor_key = %s", (cursor_key,))
            row = cur.fetchone()
        return int(row["through_id"]) if row is not None else 0

    def set_cursor(self, cursor_key: str, through_id: int) -> None:
        """워커 커서를 단조 증가(`GREATEST`) 보장으로 갱신해 역행을 방지한다."""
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
        """지정 접두어로 시작하는 워커 커서 행을 모두 삭제해 처음부터 재처리할 수 있게 한다."""
        with self.transaction() as cur:
            cur.execute("DELETE FROM worker_cursor WHERE cursor_key LIKE %s", (f"{prefix}%",))

    # ---------------- ai_model / ai_infer ----------------
    def get_ai_model(self, model_id: int) -> dict[str, Any] | None:
        """`ai_model.id`로 AI 모델 메타데이터 1행을 조회한다."""
        with self.cursor() as cur:
            cur.execute("SELECT * FROM ai_model WHERE id = %s", (int(model_id),))
            return cur.fetchone()

    def get_default_ai_model(self) -> dict[str, Any] | None:
        """기본 모델(`file_key = 'default'`) 행을 조회한다."""
        with self.cursor() as cur:
            cur.execute("SELECT * FROM ai_model WHERE file_key = 'default' LIMIT 1")
            return cur.fetchone()

    def list_all_model_file_keys(self) -> list[str]:
        """DB `ai_model`에 등록된 모든 `file_key` 목록을 반환한다(기동 시 고아 파일 정리 기준)."""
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
        """학습 완료된 `ai_model` 행에 검증 점수 통계·임계치·소요시간을 기록하고 `ready`로 전환한다.

        `WHERE status = 'training'` 조건으로 취소/실패 처리된 모델이 덮어써지는 경쟁 상태를 방지한다.
        """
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
        """학습 실패 시 `ai_model` 상태를 `failed`로 전환하고 오류 메시지(최대 2000자)를 저장한다."""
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
        """학습 취소 요청 시 `training` 상태인 모델 행을 `canceled`로 전환한다."""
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
        """초음파 AI 추론 결과를 `ai_infer`에 INSERT하고 자동 추론(`auto`)이면 장치 캐시도 갱신한다.

        Returns:
            새로 생성된 `ai_infer.id`.
        """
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
            # 자동 추론 결과는 현장 감시(site_watch)가 빠르게 참조하도록 device.last_auto_infer_id를 동기화한다.
            if source == "auto":
                cur.execute(
                    "UPDATE device SET last_auto_infer_id = %s WHERE mac = %s",
                    (infer_id, norm_mac),
                )
        return infer_id

    def get_device_for_auto_infer(self, mac: str) -> dict[str, Any] | None:
        """자동 추론 여부 및 활성 모델(`active_model_id`) 확인을 위해 장치 정보를 조회한다."""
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
        """커서 이후 `inserted_at`이 안정구간(기본 3초)을 지난 패킷을 `id` 오름차순으로 조회한다.

        동시 트랜잭션 커밋 순서 역전으로 인해 AUTO_INCREMENT `id`가 뒤늦게 커밋되는 패킷을
        건너뛰지 않도록 `inserted_at < DATE_SUB(NOW(3), INTERVAL stable_window_s SECOND)` 조건을 강제한다.
        """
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
        """보관 일수를 초과한 `packet` 행을 최대 `limit`건씩 삭제한다(AI 학습 참조 패킷 보호).

        `NOT EXISTS (SELECT 1 FROM ai_model_packet ...)` 조건으로 모델 학습에 사용된 패킷을 보존하며,
        단일 테이블 `ORDER BY id ASC LIMIT` 삭제로 락 경합을 최소화한다.
        """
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
        """현재 활성화된 진동 통계 프로파일(`app_setting.stat_profile_active`) 행을 조회한다.

        활성 프로파일이 없거나 삭제되었으면 가장 최근 생성된 `stat_profile` 행으로 폴백한다.
        """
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
        """새 진동 통계 프로파일을 `stat_profile`에 생성하고 필요 시 `stat_profile_active`로 활성화한다."""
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
        """통계 메타 테이블(`stat_meta` 또는 `ultra_stat_meta`)에 키-값을 UPSERT한다."""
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
        """통계 메타 테이블(`stat_meta` 또는 `ultra_stat_meta`)에서 지정 키의 값과 갱신 시각을 조회한다."""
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
        """현장 센서별 현재 상태를 `site_state`에 반영하고 상태 전이 이력을 `site_state_history`에 기록한다.

        전이 처리 규칙:
        - 최초 관측 센서는 `site_state`에만 INSERT하고 전이 이벤트를 생성하지 않는다.
        - `ok <-> good` 간 전환은 정상 범위 내 세부 변화로 보아 `since`·이력을 갱신하지 않는다.
        - 그 외 상태 전이 발생 시 `site_state_history`에 기록하고 알람 통지용 이벤트 목록을 반환한다.
        - `keep_days`(기본 180일) 이전의 오래된 상태 이력은 자동 정리한다.
        """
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
                    # 최초 등록 센서는 기준 스냅샷만 저장하고 알림 이벤트는 발생시키지 않는다.
                    cur.execute(
                        """
                        INSERT INTO site_state (mac, state, link, alarm, since, checked_at)
                        VALUES (%s, %s, %s, %s, %s, %s)
                        """,
                        (mac, state, link, alarm, now_str, now_str),
                    )
                    continue

                prev_state = str(before["state"])
                # ok <-> good 전환은 둘 다 정상 상태이므로 전이 이력을 남기지 않고 현재 상태만 갱신한다.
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

                # 의미 있는 상태 전이 발생: since 시각을 갱신하고 히스토리 테이블에 이력을 추가한다.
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

            # 보관 기한이 지난 오래된 상태 전이 이력을 정리한다.
            cur.execute("DELETE FROM site_state_history WHERE changed_at < %s", (cutoff_str,))
        return events
