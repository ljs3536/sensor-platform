"""환경 설정(Settings) 로드 및 한국 표준시(KST, UTC+09:00) 시각 정규화 유틸리티.

역할 및 책임:
- 컨테이너/실행 환경 변수에서 DB 접속, 내부 토큰, 모델 저장 경로, AI 워커 풀 크기·타임아웃,
  백그라운드 워커 폴링 주기·보관 정책 설정을 읽어 불변 `Settings` 데이터클래스로 제공한다.
- MariaDB `DATETIME(3)` 및 `hour` 버킷 키와 일관되게 동작하도록 KST 기준 시각 포맷/파싱 함수를 제공한다.

주요 연동 대상:
- OS 환경 변수(`COMPUTE_ROLE`, `DB_*`, `INTERNAL_TOKEN`, `MODEL_DIR`, `FAST_*`, `AUTO_INFER_*`, `STATS_*`, `SITE_WATCH_*`, `RETENTION_*`).
- `app.main`, `app.db`, `app.ai.*`, `app.workers.*` 전반에서 공통 참조.
"""

from __future__ import annotations

import os
from dataclasses import dataclass
from datetime import datetime, timedelta, timezone
from pathlib import Path

# 한국 표준시(KST, UTC+09:00) 고정 타임존 객체
KST = timezone(timedelta(hours=9))


def now_kst() -> datetime:
    """현재 시각을 KST(+09:00) timezone-aware `datetime`으로 반환한다."""
    return datetime.now(KST)


def format_dt_ms(dt: datetime | None = None) -> str:
    """시각을 MariaDB `DATETIME(3)` 호환 문자열('YYYY-MM-DD HH:MM:SS.mmm')로 변환한다.

    Args:
        dt: 변환할 `datetime` 객체. `None`이면 현재 KST 시각을 사용한다.

    Returns:
        밀리초 3자리까지 포맷된 KST 기준 시각 문자열.
    """
    target = dt if dt is not None else now_kst()
    # timezone 정보가 있으면 KST로 변환해 DB 세션(+09:00)과 오프셋을 일치시킨다.
    if target.tzinfo is not None:
        target = target.astimezone(KST)
    return target.strftime("%Y-%m-%d %H:%M:%S.") + f"{target.microsecond // 1000:03d}"


def format_hour_dt(dt_or_str: str | datetime) -> str:
    """시각을 MariaDB DATETIME(3) 정각 형식('YYYY-MM-DD HH:00:00.000')으로 변환한다.

    Args:
        dt_or_str: `datetime` 객체 또는 ISO/MySQL 형식 시각 문자열.

    Returns:
        분·초·밀리초를 0으로 절삭한 정각 문자열(통계 테이블 `hour` 버킷 키).
    """
    if isinstance(dt_or_str, datetime):
        t = dt_or_str.astimezone(KST) if dt_or_str.tzinfo is not None else dt_or_str
        return t.strftime("%Y-%m-%d %H:00:00.000")
    # 문자열 입력 시 ISO 'T' 구분자를 공백으로 치환한 뒤 'YYYY-MM-DD HH'(13자)를 추출한다.
    text = str(dt_or_str or "").strip().replace("T", " ")
    if len(text) < 13:
        raise ValueError(f"시각 형식 오류: {dt_or_str!r}")
    return text[:13] + ":00:00.000"


def parse_dt_naive_kst(value: Any) -> datetime | None:
    """다양한 시각 입력(`datetime`, ISO 문자열, `Z` 접미사 등)을 KST naive `datetime`으로 정규화한다.

    Args:
        value: 파싱할 시각 값(`datetime`, 문자열 또는 `None`).

    Returns:
        tzinfo가 제거된 KST 기준 naive `datetime`. 비어 있거나 파싱 불가하면 `None`.
    """
    if value is None or value == "":
        return None
    if isinstance(value, datetime):
        return value.astimezone(KST).replace(tzinfo=None) if value.tzinfo is not None else value
    text = str(value).strip()
    if not text:
        return None
    try:
        # 공백 구분자와 UTC 'Z' 표기를 Python fromisoformat 호환 형식으로 정규화한다.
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
    """정수 환경 변수를 읽어 `[low, high]` 범위로 클램핑한다(실패 시 `default` 반환)."""
    try:
        val = int(os.getenv(name, str(default)).strip())
        return max(low, min(high, val))
    except (TypeError, ValueError):
        return default


def _env_float(name: str, default: float, low: float = 0.0) -> float:
    """실수 환경 변수를 읽어 하한(`low`) 이상이면 반환하고, 아니면 `default`를 반환한다."""
    try:
        val = float(os.getenv(name, str(default)).strip())
        return val if val >= low else default
    except (TypeError, ValueError):
        return default


def _env_bool(name: str, default: bool) -> bool:
    """불리언 환경 변수(`1/true/yes/on` 참, `0/false/no/off` 거짓). 비었거나 모르는 값이면 `default`."""
    raw = os.getenv(name, "").strip().lower()
    if raw in ("1", "true", "yes", "on"):
        return True
    if raw in ("0", "false", "no", "off"):
        return False
    return default


@dataclass(frozen=True)
class Settings:
    """`sensor-compute-ai` 런타임 전역 설정 불변 객체.

    `COMPUTE_ROLE` 값에 따라 API 서버 전용(`api`), 백그라운드 워커 전용(`worker`),
    또는 통합 모드(`all`)로 기동 역할을 제어한다.
    """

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
    # Phase B: 현장 감시·보관 삭제는 Spring(SiteWatchScheduler·RetentionScheduler)이 맡는다.
    # 되돌릴 때만 compute 쪽을 켜고 Spring 쪽(SITE_WATCH_ENABLED/RETENTION_ENABLED)을 끈다(과도기 이중 실행 방지).
    site_watch_enabled: bool = False
    retention_enabled: bool = False

    @property
    def run_api(self) -> bool:
        """내부 HTTP API 및 학습 워커 풀 실행 대상 역할(`all` 또는 `api`) 여부를 반환한다."""
        return self.compute_role in ("all", "api")

    @property
    def run_worker(self) -> bool:
        """백그라운드 워커(자동추론·통계·현장감시·보관삭제) 실행 대상 역할(`all` 또는 `worker`) 여부를 반환한다."""
        return self.compute_role in ("all", "worker")

    @classmethod
    def from_env(cls) -> "Settings":
        """OS 환경 변수를 파싱해 기본값·범위가 적용된 `Settings` 인스턴스를 생성한다."""
        role = os.getenv("COMPUTE_ROLE", "all").strip().lower()
        # 허용되지 않은 역할 문자열은 안전하게 통합 모드('all')로 폴백한다.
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
            site_watch_enabled=_env_bool("SITE_WATCH_ENABLED", False),
            retention_enabled=_env_bool("RETENTION_ENABLED", False),
        )


from typing import Any  # noqa: E402
