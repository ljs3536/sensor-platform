"""초음파 FFT 크기 M -> 추정 dB SPL 변환 (web_ultrasonic/src/ultrasonic_db.py 이식)."""

from __future__ import annotations

from typing import Any

import numpy as np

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
    return {"offset_db": DEFAULT_OFFSET_DB, "corrections": [list(p) for p in DEFAULT_CORRECTIONS]}


def clean_config(value: Any) -> dict[str, Any]:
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
        points[round(khz, 6)] = round(db, 6)
    return {"offset_db": round(offset, 6), "corrections": [[k, points[k]] for k in sorted(points)]}


def load_config(db: Any | None = None) -> dict[str, Any]:
    if db is not None:
        try:
            saved = db.get_setting(SETTING_KEY)
            if isinstance(saved, dict) and saved:
                return clean_config(saved)
        except Exception:
            pass
    return default_config()


def correction_db(freq_khz: Any, config: dict[str, Any]) -> np.ndarray:
    freq = np.asarray(freq_khz, dtype=np.float64)
    points = config.get("corrections") or []
    if not points:
        return np.zeros_like(freq)
    xs = np.array([p[0] for p in points], dtype=np.float64)
    ys = np.array([p[1] for p in points], dtype=np.float64)
    return np.interp(freq, xs, ys)


def to_db_spl(freq_khz: Any, magnitude: Any, config: dict[str, Any] | None = None) -> np.ndarray:
    cfg = config or default_config()
    amp = np.asarray(magnitude, dtype=np.float64)
    with np.errstate(divide="ignore", invalid="ignore"):
        level = np.where(amp > 0, 20.0 * np.log10(amp), np.nan)
    return level + float(cfg.get("offset_db", DEFAULT_OFFSET_DB)) + correction_db(freq_khz, cfg)


def describe(config: dict[str, Any]) -> str:
    count = len(config.get("corrections") or [])
    corr = f" + 주파수 보정({count}점, 직선 보간)" if count else ""
    return (
        f"{UNIT_LABEL} = 20·log10(M) + {config.get('offset_db', DEFAULT_OFFSET_DB):g}"
        f"{corr} · 45 kHz·NM·Hann 기준 추정값(실측 교정 전)"
    )
