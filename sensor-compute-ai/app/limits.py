"""ISO 20816-3 Group 2 진동 평가 구간 판정 (web_db/src/limits.py 이식)."""

from __future__ import annotations

from typing import Any

ZONE_LIMIT_DEFAULT = 4.5
ZONE_GOOD_RATIO = 1.4 / 4.5
ZONE_CAUTION_RATIO = 2.8 / 4.5
ZONE_TEXT = {"good": "양호", "caution": "주의", "warn": "경고", "over": "위험"}


def zone_bounds(limit: Any, good: Any = None, caution: Any = None) -> dict[str, Any]:
    try:
        limit_val = float(limit)
    except (TypeError, ValueError):
        limit_val = ZONE_LIMIT_DEFAULT
    if not limit_val > 0:
        limit_val = ZONE_LIMIT_DEFAULT
    try:
        good_val, caution_val = float(good), float(caution)
        custom = 0 < good_val < caution_val < limit_val
    except (TypeError, ValueError):
        custom = False
        good_val = caution_val = 0.0
    if not custom:
        good_val = limit_val * ZONE_GOOD_RATIO
        caution_val = limit_val * ZONE_CAUTION_RATIO
    return {"good": good_val, "caution": caution_val, "limit": limit_val, "custom": custom}


def zone_of(value: float, zones: dict[str, Any]) -> str:
    val = float(value)
    if val >= zones["limit"]:
        return "over"
    if val >= zones["caution"]:
        return "warn"
    if val >= zones["good"]:
        return "caution"
    return "good"
