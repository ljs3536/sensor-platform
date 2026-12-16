"""MEMS(ADXL) 가속도 센서의 g/LSB 환산 스케일 및 주파수·감도 구간 보정 모듈.

역할 및 책임:
- ADXL 원시 카운트(LSB)를 중력가속도(`g`)로 변환하는 기본 스케일(`1/256 g/LSB`) 및 DB 저장값 조회를 담당한다.
- MEMS 내부 클럭 오차 보정(`frequency_divisor`, 측정 주파수를 나눔)과 3구간 선형 감도 응답 곡선
  (저주파 상수 / 중간 구간 선형 기울기 / 고주파 상수)을 검증·적용한다.

주요 연동 대상:
- MariaDB `app_setting`(`mems_correction`, `mems_lsb_scale`), `app.settings_schema`(설정 검증 단일 출처),
  `app.vibration_service`, `app.analysis_curves` (FFT/PSD/SRSS 계산 파이프라인), NumPy.
"""

from __future__ import annotations

import math
from typing import Any

import numpy as np

# ADXL 기본 스케일(1 LSB = 1/256 g ≈ 0.00390625 g) 및 app_setting 키 정의
MEMS_DEFAULT_G_PER_LSB = 1.0 / 256.0
MEMS_SETTING_KEY = "mems_correction"
MEMS_SCALE_SETTING_KEY = "mems_lsb_scale"

# 공장 기본 MEMS 주파수·감도 보정 파라미터 (60 Hz 이하 / 60~360 Hz 선형 / 360 Hz 초과)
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
    """MEMS 주파수·감도 보정 설정 딕셔너리를 검증하고 누락 항목을 기본값으로 채운다.

    Args:
        values: 사용자 입력 또는 DB 저장 보정 설정 딕셔너리.

    Returns:
        타입과 범위가 검증된 보정 설정 딕셔너리.

    Raises:
        ValueError: 유한하지 않은 숫자, 0 이하의 나눗수/감도, 잘못된 주파수 경계 등일 때.
    """
    result = dict(MEMS_CORRECTION_DEFAULTS)
    if isinstance(values, dict):
        result.update(values)
    # 모든 수치 파라미터를 float으로 변환하고 NaN/Inf 여부를 검사한다.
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
    # 선형 구간 양 끝점(low_hz, high_hz)에서 감도가 양수이면 구간 전체가 양수임이 보장된다.
    for f in (result["low_hz"], result["high_hz"]):
        if result["mid_intercept"] - f * result["mid_slope"] <= 0:
            raise ValueError("중간 구간 전체에서 감도가 양수여야 합니다.")
    result["frequency_enabled"] = bool(result["frequency_enabled"])
    result["sensitivity_enabled"] = bool(result["sensitivity_enabled"])
    return result


def load_mems_g_per_lsb(db: Any | None = None) -> float:
    """DB `app_setting.mems_lsb_scale`에서 `g_per_lsb` 값을 조회한다(오류 시 기본값 `1/256`).

    Args:
        db: `Database` 인스턴스(선택). `None`이거나 조회 실패 시 공장 기본값을 사용한다.

    Returns:
        유효한 양수 g/LSB 환산 계수(`0 < val <= 10`).
    """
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
    """DB `app_setting.mems_correction`에서 MEMS 보정 설정을 불러와 검증한다(실패 시 기본값)."""
    if db is not None:
        try:
            saved = db.get_setting(MEMS_SETTING_KEY)
            if isinstance(saved, dict) and saved:
                return validate_mems_correction(saved)
        except Exception:
            pass
    return dict(MEMS_CORRECTION_DEFAULTS)


def mems_sensitivity(measured_hz: Any, config: dict[str, Any]) -> np.ndarray:
    """측정 주파수 배열(Hz)에 대한 MEMS 3구간 감도 응답 계수 배열을 계산한다.

    구간 정의:
    - `f <= low_hz`: `low_sensitivity`
    - `low_hz < f <= high_hz`: `mid_intercept - f * mid_slope`
    - `f > high_hz`: `high_sensitivity`

    Args:
        measured_hz: 보정 전 측정 주파수(Hz) 스칼라 또는 배열.
        config: 검증된 MEMS 보정 설정 딕셔너리.

    Returns:
        주파수별 상대 감도(무차원) `float64` 배열.
    """
    f = np.asarray(measured_hz, dtype=np.float64)
    # 3구간 분기 감도 곡선(저주파 상수 / 중간 선형 감쇠 / 고주파 상수) 계산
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
    """MEMS FFT 스펙트럼에 감도 보정과 주파수 클럭 보정을 순차 적용한다.

    Args:
        measured_hz: 보정 전 FFT 주파수 축(Hz).
        g_amplitude: 가속도 진폭 배열(g 또는 √PSD; Count 단위일 때는 `apply_sensitivity=False`).
        config: 검증된 MEMS 보정 설정 딕셔너리.
        apply_sensitivity: 감도 나눗셈 보정 적용 여부(Count 모드에서는 False).

    Returns:
        `(보정된 주파수 Hz 배열, 보정된 진폭 배열)` 튜플.
    """
    frequency = np.asarray(measured_hz, dtype=np.float64)
    amplitude = np.asarray(g_amplitude, dtype=np.float64)
    # 감도 보정은 보정 전 측정 주파수 기준으로 감도를 조회해 진폭을 나눈다.
    if config["sensitivity_enabled"] and apply_sensitivity:
        amplitude = amplitude / mems_sensitivity(frequency, config)
    # 주파수 클럭 보정은 측정 주파수를 frequency_divisor로 나누어 실제 주파수로 스케일한다.
    if config["frequency_enabled"]:
        frequency = frequency / config["frequency_divisor"]
    return frequency, amplitude
