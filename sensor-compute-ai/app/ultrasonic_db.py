"""초음파 FFT 스펙트럼 크기(M)를 추정 음압 레벨(dB SPL)로 환산하는 보정 모듈.

역할 및 책임:
- 초음파 센서 H 프레임의 320개 주파수 빈 크기(M)에 대해
  `dB SPL = 20·log10(M) + offset_db + 주파수별 선형 보간 보정(dB)` 수식을 적용한다.
- 45 kHz 기준 기본 오프셋(63.4 dB) 및 25~80 kHz 주파수 보정 테이블의 검증·DB 로드를 제공한다.

주요 연동 대상:
- MariaDB `app_setting.ultrasonic_db`, `app.settings_schema`(검증 단일 출처),
  `app.vibration_service.compute_ultrasonic_packets`, `app.workers.stats_worker`(초음파 매시간 Leq 집계), NumPy.
"""

from __future__ import annotations

from typing import Any

import numpy as np

# app_setting 키 및 45 kHz·NM·Hann 기준 공장 기본 오프셋/주파수 보정점([kHz, dB])
SETTING_KEY = "ultrasonic_db"
DEFAULT_OFFSET_DB = 63.4
DEFAULT_CORRECTIONS = [
    [25.0, 15.8], [30.0, 13.8], [35.0, 9.3], [40.0, 5.8], [45.0, 0.0],
    [50.0, 4.8], [55.0, 10.8], [59.0, 14.3], [62.0, 11.8], [65.0, 12.8],
    [70.0, 14.3], [75.0, 15.8], [80.0, 16.8],
]
MAX_CORRECTION_POINTS = 200
UNIT_LABEL = "추정 dB SPL"


def default_config() -> dict[str, Any]:
    """공장 기본 초음파 dB SPL 환산 설정의 깊은 복사본을 반환한다."""
    return {"offset_db": DEFAULT_OFFSET_DB, "corrections": [list(p) for p in DEFAULT_CORRECTIONS]}


def clean_config(value: Any) -> dict[str, Any]:
    """초음파 dB SPL 환산 설정을 검증·정규화해 kHz 오름차순으로 정렬한다.

    Args:
        value: `offset_db`와 `corrections`(`[khz, db]` 또는 `{"khz", "db"}`)를 포함한 딕셔너리.

    Returns:
        소수점 6자리로 반올림되고 중복 주파수가 정리된 설정 딕셔너리.

    Raises:
        ValueError: 기준 상수(-300~300 dB), 보정점 개수(최대 200), 주파수(>0 kHz) 또는 보정치(-120~120 dB) 범위 오류 시.
    """
    value = value or {}
    try:
        offset = float(value.get("offset_db", DEFAULT_OFFSET_DB))
    except (TypeError, ValueError):
        raise ValueError("기준 상수(dB)는 숫자여야 합니다") from None
    if not np.isfinite(offset) or abs(offset) > 300:
        raise ValueError("기준 상수(dB)는 -300~300 사이 숫자여야 합니다")
    points: dict[float, float] = {}
    raw_points = value.get("corrections") or []
    if len(raw_points) > MAX_CORRECTION_POINTS:
        raise ValueError(f"주파수 보정 점은 {MAX_CORRECTION_POINTS}개까지입니다")
    # 보정점 리스트/딕셔너리 두 형식을 모두 수용하고 동일 kHz는 마지막 값으로 덮어쓴다.
    for index, item in enumerate(raw_points, 1):
        try:
            if isinstance(item, dict):
                khz, db = float(item.get("khz")), float(item.get("db"))
            else:
                khz, db = float(item[0]), float(item[1])
        except (TypeError, ValueError, IndexError, KeyError):
            raise ValueError(f"주파수 보정 {index}번째 줄: 'kHz dB' 두 숫자여야 합니다") from None
        if not (np.isfinite(khz) and np.isfinite(db)) or khz <= 0 or abs(db) > 120:
            raise ValueError(f"주파수 보정 {index}번째 줄: kHz는 0보다 크고, dB는 -120~120이어야 합니다")
        points[round(khz, 6)] = round(db, 6)
    return {"offset_db": round(offset, 6), "corrections": [[k, points[k]] for k in sorted(points)]}


def load_config(db: Any | None = None) -> dict[str, Any]:
    """DB `app_setting.ultrasonic_db`에서 보정 설정을 읽어 검증한다(미설정·실패 시 기본값)."""
    if db is not None:
        try:
            saved = db.get_setting(SETTING_KEY)
            if isinstance(saved, dict) and saved:
                return clean_config(saved)
        except Exception:
            pass
    return default_config()


def correction_db(freq_khz: Any, config: dict[str, Any]) -> np.ndarray:
    """주파수 배열(kHz)에 대해 보정 테이블을 구간 선형 보간(np.interp)한 dB 보정치를 반환한다.

    테이블 범위 바깥 주파수는 양 끝점 보정값으로 클램핑(np.interp 기본 동작)된다.
    """
    freq = np.asarray(freq_khz, dtype=np.float64)
    points = config.get("corrections") or []
    if not points:
        return np.zeros_like(freq)
    xs = np.array([p[0] for p in points], dtype=np.float64)
    ys = np.array([p[1] for p in points], dtype=np.float64)
    return np.interp(freq, xs, ys)


def to_db_spl(freq_khz: Any, magnitude: Any, config: dict[str, Any] | None = None) -> np.ndarray:
    """초음파 주파수(kHz)와 스펙트럼 크기(M)를 추정 dB SPL 배열로 변환한다.

    수식: `20 * log10(M) + offset_db + correction_db(freq_khz)` (M <= 0 빈은 NaN 처리).

    Args:
        freq_khz: 주파수 배열(kHz).
        magnitude: 스펙트럼 크기(M, 선형 진폭) 배열.
        config: 초음파 dB 보정 설정(미지정 시 공장 기본값).

    Returns:
        추정 dB SPL `float64` 배열.
    """
    cfg = config or default_config()
    amp = np.asarray(magnitude, dtype=np.float64)
    # 0 이하 진폭에서 log10 경고 대신 NaN을 기록한다.
    with np.errstate(divide="ignore", invalid="ignore"):
        level = np.where(amp > 0, 20.0 * np.log10(amp), np.nan)
    return level + float(cfg.get("offset_db", DEFAULT_OFFSET_DB)) + correction_db(freq_khz, cfg)


def describe(config: dict[str, Any]) -> str:
    """현재 초음파 dB SPL 환산 공식과 보정점 개수를 UI 표시용 한 줄 문구로 포맷한다."""
    count = len(config.get("corrections") or [])
    corr = f" + 주파수 보정({count}점, 직선 보간)" if count else ""
    return (
        f"{UNIT_LABEL} = 20·log10(M) + {config.get('offset_db', DEFAULT_OFFSET_DB):g}"
        f"{corr} · 45 kHz·NM·Hann 기준 추정값(실측 교정 전)"
    )
