"""환경 설정 및 KST 시각 정규화 유틸리티."""

from __future__ import annotations

import os
from dataclasses import dataclass
from datetime import datetime, timedelta, timezone
from pathlib import Path

KST = timezone(timedelta(hours=9))


def now_kst() -> datetime:
    """현재 한국 표준시(KST, +09:00)."""
    return datetime.now(KST)


def format_dt_ms(dt: datetime | None = None) -> str:
    """MariaDB DATETIME(3) 호환 문자열('YYYY-MM-DD HH:MM:SS.fff', KST)."""
    target = dt if dt is not None else now_kst()
    if target.tzinfo is not None:
        target = target.astimezone(KST)
    return target.strftime("%Y-%m-%d %H:%M:%S.") + f"{target.microsecond // 1000:03d}"


def normalize_received_at(value: str | datetime | None) -> str:
    """다양한 ISO/문자열 시각을 MariaDB DATETIME(3) KST 형식으로 정규화한다."""
    if value is None or value == "":
        return format_dt_ms()
    if isinstance(value, datetime):
        return format_dt_ms(value)
    text = str(value).strip()
    if not text:
        return format_dt_ms()
    try:
        iso_candidate = text.replace(" ", "T")
        if iso_candidate.endswith("Z"):
            iso_candidate = iso_candidate[:-1] + "+00:00"
        parsed = datetime.fromisoformat(iso_candidate)
        return format_dt_ms(parsed)
    except ValueError:
        return format_dt_ms()


def kst_date_bucket(received_at: str, mode: str = "day") -> str:
    """dedup_key용 KST 날짜/시간 버킷을 추출한다(기본 'day' -> YYYYMMDD)."""
    norm = normalize_received_at(received_at)
    digits = norm[:10].replace("-", "")  # YYYYMMDD
    m = (mode or "day").strip().lower()
    if m == "hour":
        return digits + norm[11:13]      # YYYYMMDDHH
    if m == "minute":
        return digits + norm[11:13] + norm[14:16]
    return digits


@dataclass(frozen=True)
class Settings:
    db_host: str
    db_port: int
    db_name: str
    db_user: str
    db_password: str
    internal_token: str
    csv_dir: Path
    spool_dir: Path
    dedup_bucket_mode: str
    spool_replay_interval_s: float
    puback_deadline_s: float
    auto_connect_enabled: bool
    db_queue_maxsize: int
    # MQTT 영구 세션: 고정 client_id + clean_session=False 이면 ingestor 재기동 중 도착한 QoS1 메시지를
    # 브로커가 보관했다가 재접속 시 전달한다(재기동 공백 유실 방지). replicas=1 단일 소유 전제.
    mqtt_client_id: str = "sensor-ingestor"
    mqtt_clean_session: bool = False

    @classmethod
    def from_env(cls) -> "Settings":
        return cls(
            db_host=os.getenv("DB_HOST", "127.0.0.1"),
            db_port=int(os.getenv("DB_PORT", "3306")),
            db_name=os.getenv("DB_NAME", "sensor_platform"),
            db_user=os.getenv("DB_USER", "sensor_app"),
            db_password=os.getenv("DB_PASSWORD", "sensor_app_pw_change_me"),
            internal_token=os.getenv("INTERNAL_TOKEN", "dev-internal-token-change-me"),
            csv_dir=Path(os.getenv("CSV_DIR", "/data/csv")),
            spool_dir=Path(os.getenv("SPOOL_DIR", "/data/spool")),
            dedup_bucket_mode=os.getenv("DEDUP_BUCKET_MODE", "day").strip().lower() or "day",
            spool_replay_interval_s=float(os.getenv("SPOOL_REPLAY_INTERVAL_S", "2.0")),
            puback_deadline_s=float(os.getenv("PUBACK_DEADLINE_S", "15.0")),
            auto_connect_enabled=os.getenv("AUTO_CONNECT_ENABLED", "true").strip().lower() not in ("0", "false", "no"),
            db_queue_maxsize=int(os.getenv("DB_QUEUE_MAXSIZE", "10000")),
            mqtt_client_id=os.getenv("MQTT_CLIENT_ID", "sensor-ingestor").strip() or "sensor-ingestor",
            mqtt_clean_session=os.getenv("MQTT_CLEAN_SESSION", "false").strip().lower() in ("1", "true", "yes"),
        )
