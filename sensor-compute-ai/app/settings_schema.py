"""Spring이 저장하는 계산 설정의 기본값 조회·검증 단일 출처(Single Source of Truth) 모듈.

역할 및 책임:
- Spring(`/api/analysis/*`, `/api/stats/vibration/profiles`)이 `app_setting` / `stat_profile`에
  설정을 저장하기 전에 `POST /internal/compute/validate`로 호출하는 정규화·검증 규칙을 관리한다.
- 분석 화면 및 설정 화면 초기화에 필요한 현재 DB 반영 기본값·공장 기본값·옵션 목록을
  `GET /internal/compute/defaults` 응답 형태로 조합한다.

지원 설정 종류(`KINDS`):
- `mems_correction` : MEMS 주파수·감도 보정 (`mems.validate_mems_correction`)
- `mems_lsb_scale`  : `{"g_per_lsb": 0 < x <= 10}`
- `ultrasonic_db`   : 초음파 dB SPL 환산 보정 (`ultrasonic_db.clean_config`)
- `stat_profile`    : 진동 매시간 통계 계산 기준 (필터·창함수·PSD·PIEZO·MEMS 보정)

주요 연동 대상:
- Spring 백엔드(`/internal/compute/defaults`, `/internal/compute/validate`),
  MariaDB(`app_setting`), `app.mems`, `app.ultrasonic_db`, `app.signal_proc`, `app.vibration_service`.
"""

from __future__ import annotations

import copy
import math
from typing import Any

from app import mems, signal_proc as sp, ultrasonic_db
from app.vibration_service import (
    DEFAULT_STAT_FILTERS,
    DEFAULT_STAT_PIEZO,
    DEFAULT_STAT_PSD,
    default_analysis_options,
    default_stat_profile_settings,
)

KINDS = ("mems_correction", "mems_lsb_scale", "ultrasonic_db", "stat_profile")


def _number(value: Any, name: str, low: float | None = None, high: float | None = None, low_open: bool = False) -> float:
    """유한한 실수 여부 및 하한(`low`, 개구간 옵션 `low_open`)·상한(`high`) 범위를 검증한다."""
    try:
        number = float(value)
    except (TypeError, ValueError):
        raise ValueError(f"{name}: 숫자가 필요합니다") from None
    if not math.isfinite(number):
        raise ValueError(f"{name}: 숫자가 필요합니다")
    if low is not None and (number <= low if low_open else number < low):
        raise ValueError(f"{name}: {low:g}{'보다 커야' if low_open else ' 이상이어야'} 합니다")
    if high is not None and number > high:
        raise ValueError(f"{name}: {high:g} 이하여야 합니다")
    return number


def validate_stat_profile(raw: Any, db: Any | None = None) -> dict[str, Any]:
    """진동 통계 프로파일 설정을 검증하고 누락된 항목은 현재 기본값으로 채워 반환한다.

    Args:
        raw: 사용자가 제출한 통계 기준 JSON 딕셔너리.
        db: 현재 저장된 MEMS 스케일·보정 기본값을 참조할 `Database` 인스턴스(선택).

    Returns:
        `piezo`, `g_per_lsb`, `correction`, `filters`, `window`, `psd`가 정규화된 딕셔너리.

    Raises:
        ValueError: HPF >= LPF, 지원하지 않는 창함수/PSD 구간, 범위 초과 파라미터 등일 때.
    """
    raw = raw if isinstance(raw, dict) else {}
    # 1) HPF / LPF / Notch 주파수 영역 필터 기준 검증
    filters_in = raw.get("filters") if isinstance(raw.get("filters"), dict) else {}
    filters: dict[str, Any] = {}
    for key, base in DEFAULT_STAT_FILTERS.items():
        item = dict(base)
        item.update(filters_in.get(key) or {})
        label = {"hpf": "HPF", "lpf": "LPF", "notch": "Notch"}[key]
        clean: dict[str, Any] = {"on": bool(item.get("on")), "hz": _number(item.get("hz"), f"{label} 주파수", 0, None, True)}
        if key == "notch":
            clean["width"] = _number(item.get("width"), "Notch 폭", 0, None, True)
        else:
            clean["order"] = int(_number(item.get("order"), f"{label} 차수", 1, 12))
        filters[key] = clean
    if filters["hpf"]["on"] and filters["lpf"]["on"] and filters["hpf"]["hz"] >= filters["lpf"]["hz"]:
        raise ValueError("HPF 주파수는 LPF 주파수보다 작아야 합니다")

    # 2) FFT/PSD 창 함수 및 Welch PSD 파라미터 검증
    window = raw.get("window") if isinstance(raw.get("window"), dict) else {}
    name = str(window.get("name") or "Blackman").strip()
    if name not in sp.FFT_WINDOWS:
        raise ValueError(f"Window는 {', '.join(sp.FFT_WINDOWS)} 중 하나여야 합니다")

    psd = dict(DEFAULT_STAT_PSD)
    psd.update(raw.get("psd") if isinstance(raw.get("psd"), dict) else {})
    psd["segment"] = str(psd.get("segment") or "전체").strip()
    if psd["segment"] not in sp.PSD_SEGMENTS:
        raise ValueError(f"PSD 구간 N은 {', '.join(sp.PSD_SEGMENTS)} 중 하나여야 합니다")
    psd["overlap"] = _number(psd.get("overlap"), "Overlap", 0, 95)
    psd["target"] = int(_number(psd.get("target"), "평균 목표 구간", 1, 100000))

    # 3) PIEZO 환산 상수 및 MEMS g/LSB·주파수/감도 보정 설정 검증
    piezo = dict(DEFAULT_STAT_PIEZO)
    piezo.update(raw.get("piezo") if isinstance(raw.get("piezo"), dict) else {})
    piezo = {
        "vmax": _number(piezo.get("vmax"), "PIEZO Vmax", 0, None, True),
        "amax": _number(piezo.get("amax"), "PIEZO Amax", 0, None, True),
        "sensitivity": _number(piezo.get("sensitivity"), "PIEZO 감도", 0, None, True),
    }
    g_default = mems.load_mems_g_per_lsb(db)
    correction_raw = raw.get("correction") if isinstance(raw.get("correction"), dict) else mems.load_mems_correction(db)
    return {
        "piezo": piezo,
        "g_per_lsb": _number(raw.get("g_per_lsb", g_default), "g/LSB", 0, 10, True),
        "correction": mems.validate_mems_correction(correction_raw),
        "filters": filters,
        "window": {"name": name, "beta": _number(window.get("beta", 8.6), "Kaiser β", 0, 100)},
        "psd": psd,
    }


def stat_profile_summary(settings: dict[str, Any]) -> str:
    """통계 프로파일 JSON을 UI 목록용 한 줄 요약 문자열('HPF 10Hz · LPF 1000Hz · …')로 변환한다."""
    try:
        f = settings["filters"]
        parts = [
            f"HPF {f['hpf']['hz']:g}Hz" if f["hpf"]["on"] else "HPF 끔",
            f"LPF {f['lpf']['hz']:g}Hz" if f["lpf"]["on"] else "LPF 끔",
        ]
        if f["notch"]["on"]:
            parts.append(f"Notch {f['notch']['hz']:g}±{f['notch']['width'] / 2:g}Hz")
        c = settings["correction"]
        fix = [n for n, on in (("주파수", c["frequency_enabled"]), ("감도", c["sensitivity_enabled"])) if on]
        parts.append(("보정 " + "·".join(fix)) if fix else "보정 끔")
        parts.append(f"g/LSB {float(settings['g_per_lsb']):.6g}")
        p = settings.get("piezo") or DEFAULT_STAT_PIEZO
        parts.append(f"PIEZO {p['vmax']:g}V/{p['amax']:g}·{p['sensitivity']:g}mV/g")
        parts.append(f"{settings['window']['name']} · N={settings['psd']['segment']}")
        return " · ".join(parts)
    except (KeyError, TypeError, ValueError):
        return "(읽을 수 없는 기준)"


def validate(kind: str, value: Any, db: Any | None = None) -> dict[str, Any]:
    """kind별 검증. 반환값은 그대로 저장할 정리된 값. 잘못되면 ValueError."""
    if kind == "mems_correction":
        return mems.validate_mems_correction(value if isinstance(value, dict) else {})
    if kind == "mems_lsb_scale":
        src = value if isinstance(value, dict) else {}
        return {"g_per_lsb": _number(src.get("g_per_lsb"), "g/LSB", 0, 10, True)}
    if kind == "ultrasonic_db":
        return ultrasonic_db.clean_config(value if isinstance(value, dict) else {})
    if kind == "stat_profile":
        cleaned = validate_stat_profile(value, db)
        return cleaned
    raise ValueError(f"kind는 {', '.join(KINDS)} 중 하나여야 합니다")


def defaults(db: Any | None = None) -> dict[str, Any]:
    """분석 화면·설정 화면 기본값 (현재 DB 저장값 반영)."""
    us_cfg = ultrasonic_db.load_config(db)
    stat_defaults = default_stat_profile_settings(db)
    return {
        "analysis": default_analysis_options(db),
        "mems": {
            "correction": mems.load_mems_correction(db),
            "g_per_lsb": mems.load_mems_g_per_lsb(db),
            "factoryCorrection": copy.deepcopy(mems.MEMS_CORRECTION_DEFAULTS),
            "factoryGPerLsb": mems.MEMS_DEFAULT_G_PER_LSB,
        },
        "ultrasonicDb": {
            "config": us_cfg,
            "factory": ultrasonic_db.default_config(),
            "formula": ultrasonic_db.describe(us_cfg),
            "unit": ultrasonic_db.UNIT_LABEL,
        },
        "statProfile": {
            "defaults": stat_defaults,
            "summary": stat_profile_summary(stat_defaults),
            "windows": list(sp.FFT_WINDOWS),
            "segments": list(sp.PSD_SEGMENTS),
        },
        "options": {
            "windows": list(sp.FFT_WINDOWS),
            "windowCorrections": list(sp.WINDOW_CORRECTIONS),
            "psdSegments": list(sp.PSD_SEGMENTS),
        },
    }
