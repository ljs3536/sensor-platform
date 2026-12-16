"""초음파 FFT 크기 M -> 추정 dB SPL 변환 모듈 (`web_ultrasonic/src/ultrasonic_db.py` 이식).

역할 및 책임:
- STM32 초음파 센서가 전송하는 320점 FFT 크기 `M`(25.0~88.8 kHz, 200 Hz 간격)을
  실시간 그래프 표시용 `추정 dB SPL`로 환산하고, 보정 설정 검증 및 수식 설명 문자열을 생성한다.
- 저장소(MariaDB·CSV)와 AI 추론에는 항상 원본 `M`을 유지하며, dB 변환은 시각화 경로에서만 수행한다.

변환 수식 요약 (Knowles SPW0878LR5H-1 · NM · 45 kHz · Hann · FFT 1회 기준):
    ADC 피크 전압 ≈ M × 32.8 V → ÷√2 RMS → ÷ 회로 이득 6,225 → ÷ 마이크 감도 0.1259 V/Pa → P(Pa)
    dB SPL = 20·log10(P / 20 µPa) = 20·log10(M) + 63.4
    추정 dB SPL(f) = 20·log10(M(f)) + 기준 상수(offset_db) + 주파수 보정(f)
- 기준 상수: 기본 63.4 dB(회로 이득 추정치이므로 `app_setting.ultrasonic_db`로 조정 가능).
- 주파수 보정: 45 kHz 외 주파수의 감도·이득 편차를 `(kHz, dB)` 점 목록으로 선형 보간한다(구간 밖은 양 끝값 유지).
- 실측 교정 전 추정치이므로 UI에는 항상 `'추정 dB SPL'` 라벨을 표기한다.

주요 연동 대상:
- `app.ingestor_service`(초음파 뷰 생성 및 `app_setting.ultrasonic_db` 리로드), NumPy.
"""

from __future__ import annotations

from typing import Any

import numpy as np

# MariaDB app_setting 테이블의 초음파 dB 보정 설정 키
SETTING_KEY = "ultrasonic_db"
# 45 kHz 기준 기본 기준 상수(dB)
DEFAULT_OFFSET_DB = 63.4
# Knowles SPW0878LR5H-1(NM) 데이터시트 기반 기본 주파수 보정 곡선 [kHz, dB] 13점
DEFAULT_CORRECTIONS = [
    [25.0, 15.8],
    [30.0, 13.8],
    [35.0, 9.3],
    [40.0, 5.8],
    [45.0, 0.0],
    [50.0, 4.8],
    [55.0, 10.8],
    [59.0, 14.3],
    [62.0, 11.8],
    [65.0, 12.8],
    [70.0, 14.3],
    [75.0, 15.8],
    [80.0, 16.8],
]
MAX_CORRECTION_POINTS = 200
UNIT_LABEL = "추정 dB SPL"


def default_config() -> dict[str, Any]:
    """기본 초음파 dB 보정 설정 복사본을 반환한다.

    Returns:
        `{"offset_db": 63.4, "corrections": [[kHz, dB], ...]}` 형태의 새 dict.
    """
    return {"offset_db": DEFAULT_OFFSET_DB, "corrections": [list(p) for p in DEFAULT_CORRECTIONS]}


def clean_config(value: Any) -> dict[str, Any]:
    """화면·DB에서 전달받은 초음파 dB 보정 설정을 검증하고 정규화한다.

    `corrections`는 `[[kHz, dB], ...]` 또는 `[{"khz": ..., "db": ...}, ...]` 형식을 모두 지원하며,
    kHz 오름차순으로 정렬하고 동일 kHz가 중복되면 뒤쪽 값을 채택한다.

    Args:
        value: 검증할 원본 설정 dict(또는 None).

    Returns:
        소수 6자리로 반올림·정렬된 정규화 설정 dict.

    Raises:
        ValueError: 기준 상수 또는 주파수 보정 점의 형식·범위가 유효하지 않을 때.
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
        # 같은 kHz 중복 입력 시 마지막 항목으로 덮어쓰기
        points[round(khz, 6)] = round(db, 6)
    return {"offset_db": round(offset, 6), "corrections": [[k, points[k]] for k in sorted(points)]}


def correction_db(freq_khz: Any, config: dict[str, Any]) -> np.ndarray:
    """각 주파수(kHz)에 가산할 보정 dB 배열을 선형 보간으로 계산한다.

    보정 점이 비어 있으면 전 주파수 구간에 0 dB를 반환하고,
    보정 구간 바깥의 주파수는 `np.interp` 기본 동작대로 양 끝 보정값을 유지(clamping)한다.

    Args:
        freq_khz: 주파수 배열(kHz).
        config: `clean_config()`로 정규화된 보정 설정 dict.

    Returns:
        입력 `freq_khz`와 같은 형상의 보정 dB `float64` 배열.
    """
    freq = np.asarray(freq_khz, dtype=np.float64)
    points = config.get("corrections") or []
    if not points:
        return np.zeros_like(freq)
    xs = np.array([p[0] for p in points], dtype=np.float64)
    ys = np.array([p[1] for p in points], dtype=np.float64)
    return np.interp(freq, xs, ys)


def to_db_spl(freq_khz: Any, magnitude: Any, config: dict[str, Any] | None = None) -> np.ndarray:
    """초음파 FFT 크기 `M` 배열을 `추정 dB SPL` 배열로 변환한다.

    `M <= 0`인 지점은 로그 정의역 밖이므로 NaN으로 처리해 그래프에서 빈 점으로 표시한다.

    Args:
        freq_khz: 주파수 배열(kHz).
        magnitude: 센서 원본 FFT 크기 `M` 배열.
        config: 보정 설정 dict. None이면 `default_config()`를 사용한다.

    Returns:
        주파수별 추정 dB SPL `float64` 배열(`M <= 0` 지점은 NaN).
    """
    cfg = config or default_config()
    amp = np.asarray(magnitude, dtype=np.float64)
    # amp <= 0 요소에서 발생하는 log10 경고(divide/invalid)를 억제하고 NaN으로 치환
    with np.errstate(divide="ignore", invalid="ignore"):
        level = np.where(amp > 0, 20.0 * np.log10(amp), np.nan)
    return level + float(cfg.get("offset_db", DEFAULT_OFFSET_DB)) + correction_db(freq_khz, cfg)


def describe(config: dict[str, Any]) -> str:
    """화면 수식 안내 영역에 표시할 초음파 dB 변환 식 요약 문자열을 생성한다.

    Args:
        config: 현재 적용 중인 보정 설정 dict.

    Returns:
        기준 상수와 주파수 보정 점 개수가 반영된 설명 문자열.
    """
    count = len(config.get("corrections") or [])
    corr = f" + 주파수 보정({count}점, 직선 보간)" if count else ""
    return (
        f"{UNIT_LABEL} = 20·log10(M) + {config.get('offset_db', DEFAULT_OFFSET_DB):g}"
        f"{corr} · 45 kHz·NM·Hann 기준 추정값(실측 교정 전)"
    )
