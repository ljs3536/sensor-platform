"""`sensor-ai` (구 `sensor-compute-ai`) 순수 AI 엔진 환경 설정(DB 미접근, Phase D4).

역할 및 책임:
- 내부 인증 토큰, 모델 저장 디렉터리, 기본 모델 시드 디렉터리, 추론/학습 서브프로세스 풀 크기·타임아웃을
  환경 변수에서 로드해 불변 `Settings` 데이터클래스로 제공한다.
- Phase D4부터 이 서비스는 MariaDB에 접속하지 않으며 DB 관련 환경 변수를 갖지 않는다.
"""

from __future__ import annotations

import os
from dataclasses import dataclass
from pathlib import Path


def _env_int(name: str, default: int, low: int = 0, high: int = 100000) -> int:
    """정수 환경 변수를 읽어 `[low, high]` 범위로 클램핑한다."""
    try:
        val = int(os.getenv(name, str(default)).strip())
        return max(low, min(high, val))
    except (TypeError, ValueError):
        return default


def _env_float(name: str, default: float, low: float = 0.0) -> float:
    """실수 환경 변수를 읽어 하한(`low`) 이상이면 반환하고 아니면 `default`를 반환한다."""
    try:
        val = float(os.getenv(name, str(default)).strip())
        return val if val >= low else default
    except (TypeError, ValueError):
        return default


@dataclass(frozen=True)
class Settings:
    """순수 ML/DL 학습·추론 엔진 런타임 설정 불변 객체(DB 미접속)."""

    internal_token: str
    model_dir: Path
    default_model_seed_dir: Path
    infer_workers: int
    train_workers: int
    infer_timeout_s: float
    train_timeout_s: float
    use_mock_ai: bool

    @classmethod
    def from_env(cls) -> "Settings":
        """OS 환경 변수에서 순수 AI 엔진 설정을 생성한다."""
        app_root = Path(__file__).resolve().parent.parent
        return cls(
            internal_token=os.getenv("INTERNAL_TOKEN", "dev-internal-token-change-me"),
            model_dir=Path(os.getenv("MODEL_DIR", "/data/models")),
            default_model_seed_dir=Path(os.getenv("DEFAULT_MODEL_SEED_DIR", str(app_root / "default_model"))),
            infer_workers=_env_int("FAST_INFER_WORKERS", 2, 1, 8),
            train_workers=_env_int("FAST_TRAIN_WORKERS", 1, 1, 4),
            infer_timeout_s=_env_float("FAST_INFER_TIMEOUT", 60.0, 5.0),
            train_timeout_s=_env_float("AI_TRAIN_TIMEOUT_S", 3600.0, 30.0),
            use_mock_ai=os.getenv("USE_MOCK_AI", "false").strip().lower() in ("1", "true", "yes"),
        )
