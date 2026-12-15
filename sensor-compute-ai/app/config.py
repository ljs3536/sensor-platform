"""환경 설정 및 KST 시각 정규화 유틸리티."""

from __future__ import annotations

import os
from dataclasses import dataclass
from datetime import datetime, timedelta, timezone
from pathlib import Path

KST = timezone(timedelta(hours=9))


def now_kst() -> datetime:
    return datetime.now(KST)


def format_dt_ms(dt: datetime | None = None) -> str:
    target = dt if dt is not None else now_kst()
    if target.tzinfo is not None:
        target = target.astimezone(KST)
    return target.strftime("%Y-%m-%d %H:%M:%S.") + f"{target.microsecond // 1000:03d}"


def format_hour_dt(dt_or_str: str | datetime) -> str:
    """시각을 MariaDB DATETIME(3) 정각 형식('YYYY-MM-DD HH:00:00.000')으로 변환한다."""
    if isinstance(dt_or_str, datetime):
        t = dt_or_str.astimezone(KST) if dt_or_str.tzinfo is not None else dt_or_str
        return t.strftime("%Y-%m-%d %H:00:00.000")
    text = str(dt_or_str or "").strip().replace("T", " ")
    if len(text) < 13:
        raise ValueError(f"시각 형식 오류: {dt_or_str!r}")
    return text[:13] + ":00:00.000"


def parse_dt_naive_kst(value: Any) -> datetime | None:
    if value is None or value == "":
        return None
    if isinstance(value, datetime):
        return value.astimezone(KST).replace(tzinfo=None) if value.tzinfo is not None else value
    text = str(value).strip()
    if not text:
        return None
    try:
        iso = text.replace(" ", "T")
        if iso.endswith("Z"):
            iso = iso[:-1] + "+00:00"
        dt = datetime.fromisoformat(iso)
        if dt.tzinfo is not None:
            dt = dt.astimezone(KST).replace(tzinfo=None)
        return dt
    except ValueError:
        return None


def _env_int(name: str, default: int, low: int = 0, high: int = 100000) -> int:
    try:
        val = int(os.getenv(name, str(default)).strip())
        return max(low, min(high, val))
    except (TypeError, ValueError):
        return default


def _env_float(name: str, default: float, low: float = 0.0) -> float:
    try:
        val = float(os.getenv(name, str(default)).strip())
        return val if val >= low else default
    except (TypeError, ValueError):
        return default


@dataclass(frozen=True)
class Settings:
    compute_role: str  # all | api | worker
    db_host: str
    db_port: int
    db_name: str
    db_user: str
    db_password: str
    internal_token: str
    ingestor_url: str
    model_dir: Path
    default_model_seed_dir: Path
    infer_workers: int
    train_workers: int
    infer_timeout_s: float
    train_timeout_s: float
    stable_window_s: int
    auto_infer_poll_s: float
    auto_infer_batch_size: int
    auto_infer_rate_limit_hz: float
    stats_poll_s: float
    site_watch_interval_s: float
    retention_run_hour: int
    retention_batch_size: int
    alert_webhook_url: str
    use_mock_ai: bool

    @property
    def run_api(self) -> bool:
        return self.compute_role in ("all", "api")

    @property
    def run_worker(self) -> bool:
        return self.compute_role in ("all", "worker")

    @classmethod
    def from_env(cls) -> "Settings":
        role = os.getenv("COMPUTE_ROLE", "all").strip().lower()
        if role not in ("all", "api", "worker"):
            role = "all"
        app_root = Path(__file__).resolve().parent.parent
        return cls(
            compute_role=role,
            db_host=os.getenv("DB_HOST", "127.0.0.1"),
            db_port=_env_int("DB_PORT", 3306, 1, 65535),
            db_name=os.getenv("DB_NAME", "sensor_platform"),
            db_user=os.getenv("DB_USER", "sensor_app"),
            db_password=os.getenv("DB_PASSWORD", "sensor_app_pw_change_me"),
            internal_token=os.getenv("INTERNAL_TOKEN", "dev-internal-token-change-me"),
            ingestor_url=os.getenv("INGESTOR_URL", "http://ingestor:8100").rstrip("/"),
            model_dir=Path(os.getenv("MODEL_DIR", "/data/models")),
            default_model_seed_dir=Path(os.getenv("DEFAULT_MODEL_SEED_DIR", str(app_root / "default_model"))),
            infer_workers=_env_int("FAST_INFER_WORKERS", 2, 1, 8),
            train_workers=_env_int("FAST_TRAIN_WORKERS", 1, 1, 4),
            infer_timeout_s=_env_float("FAST_INFER_TIMEOUT", 60.0, 5.0),
            train_timeout_s=_env_float("AI_TRAIN_TIMEOUT_S", 3600.0, 30.0),
            stable_window_s=_env_int("WORKER_STABLE_WINDOW_S", 3, 0, 60),
            auto_infer_poll_s=_env_float("AUTO_INFER_POLL_S", 1.5, 0.1),
            auto_infer_batch_size=_env_int("AUTO_INFER_BATCH_SIZE", 20, 1, 200),
            auto_infer_rate_limit_hz=_env_float("AUTO_INFER_MAX_PER_SEC", 10.0, 0.1),
            stats_poll_s=_env_float("STATS_POLL_S", 60.0, 1.0),
            site_watch_interval_s=_env_float("SITE_WATCH_INTERVAL_S", 60.0, 1.0),
            retention_run_hour=_env_int("RETENTION_RUN_HOUR", 3, 0, 23),
            retention_batch_size=_env_int("RETENTION_BATCH_SIZE", 1000, 10, 10000),
            alert_webhook_url=os.getenv("ALERT_WEBHOOK_URL", "").strip(),
            use_mock_ai=os.getenv("USE_MOCK_AI", "false").strip().lower() in ("1", "true", "yes"),
        )


from typing import Any  # noqa: E402
