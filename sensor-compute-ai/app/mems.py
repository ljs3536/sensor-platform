"""MEMS g/LSB 스케일 및 주파수·감도 보정 계산 (web_db/src/mems.py MariaDB 이식)."""

from __future__ import annotations

import math
from typing import Any

import numpy as np

MEMS_DEFAULT_G_PER_LSB = 1.0 / 256.0
MEMS_SETTING_KEY = "mems_correction"
MEMS_SCALE_SETTING_KEY = "mems_lsb_scale"

MEMS_CORRECTION_DEFAULTS: dict[str, Any] = {
    "frequency_enabled": True,
    "sensitivity_enabled": True,
    "frequency_divisor": 1.014,
    "low_hz": 60.0,
    "high_hz": 360.0,
    "low_sensitivity": 0.99,
    "mid_intercept": 1.07,
    "mid_slope": 0.0005,
    "high_sensitivity": 0.89,
}


def validate_mems_correction(values: dict[str, Any] | None) -> dict[str, Any]:
    result = dict(MEMS_CORRECTION_DEFAULTS)
    if isinstance(values, dict):
        result.update(values)
    for name in (
        "frequency_divisor",
        "low_hz",
        "high_hz",
        "low_sensitivity",
        "mid_intercept",
        "mid_slope",
        "high_sensitivity",
    ):
        result[name] = float(result[name])
        if not math.isfinite(result[name]):
            raise ValueError(f"MEMS 보정 {name}: 유효한 숫자가 필요합니다.")
    if result["frequency_divisor"] <= 0:
        raise ValueError("주파수 나눗수는 0보다 커야 합니다.")
    if not 0 <= result["low_hz"] < result["high_hz"]:
        raise ValueError("주파수 경계는 0 <= 하한 < 상한이어야 합니다.")
    if result["low_sensitivity"] <= 0 or result["high_sensitivity"] <= 0:
        raise ValueError("저주파/고주파 감도는 0보다 커야 합니다.")
    for f in (result["low_hz"], result["high_hz"]):
        if result["mid_intercept"] - f * result["mid_slope"] <= 0:
            raise ValueError("중간 구간 전체에서 감도가 양수여야 합니다.")
    result["frequency_enabled"] = bool(result["frequency_enabled"])
    result["sensitivity_enabled"] = bool(result["sensitivity_enabled"])
    return result


def load_mems_g_per_lsb(db: Any | None = None) -> float:
    if db is not None:
        try:
            saved = db.get_setting(MEMS_SCALE_SETTING_KEY)
            if isinstance(saved, dict) and "g_per_lsb" in saved:
                val = float(saved["g_per_lsb"])
                if math.isfinite(val) and 0 < val <= 10:
                    return val
        except Exception:
            pass
    return MEMS_DEFAULT_G_PER_LSB


def load_mems_correction(db: Any | None = None) -> dict[str, Any]:
    if db is not None:
        try:
            saved = db.get_setting(MEMS_SETTING_KEY)
            if isinstance(saved, dict) and saved:
                return validate_mems_correction(saved)
        except Exception:
            pass
    return dict(MEMS_CORRECTION_DEFAULTS)


def mems_sensitivity(measured_hz: Any, config: dict[str, Any]) -> np.ndarray:
    f = np.asarray(measured_hz, dtype=np.float64)
    result = np.where(
        f <= config["low_hz"],
        config["low_sensitivity"],
        np.where(
            f <= config["high_hz"],
            config["mid_intercept"] - f * config["mid_slope"],
            config["high_sensitivity"],
        ),
    )
    if np.any(result <= 0):
        raise ValueError("MEMS 보정 감도가 0 이하입니다.")
    return result


def corrected_mems_fft(
    measured_hz: Any,
    g_amplitude: Any,
    config: dict[str, Any],
    *,
    apply_sensitivity: bool = True,
) -> tuple[np.ndarray, np.ndarray]:
    frequency = np.asarray(measured_hz, dtype=np.float64)
    amplitude = np.asarray(g_amplitude, dtype=np.float64)
    if config["sensitivity_enabled"] and apply_sensitivity:
        amplitude = amplitude / mems_sensitivity(frequency, config)
    if config["frequency_enabled"]:
        frequency = frequency / config["frequency_divisor"]
    return frequency, amplitude
