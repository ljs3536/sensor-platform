"""ISO 20816-3 Group 2 진동 속도 RMS(mm/s) 평가 구간 경계 계산 및 등급 판정 모듈.

역할 및 책임:
- 장치별 진동 SRSS 속도 한계(`limit_mm_s`, 기본 4.5 mm/s)를 기준으로 4단계 구간
  (`good` 양호 / `caution` 주의 / `warn` 경고 / `over` 위험)의 경계값을 산출하고 판정한다.
- 사용자 정의 `good`/`caution` 경계가 유효하지 않으면 ISO 20816-3 Group 2 표준 비율
  (1.4 / 2.8 / 4.5 mm/s)을 자동 적용한다.

주요 연동 대상:
- `app.vibration_service`, `app.analysis_curves` (한계선 표시·PSD 초과 판정),
  `app.workers.site_watch_worker` (현장 진동 센서 알람 상태 판정).
"""

from __future__ import annotations

from typing import Any

# ISO 20816-3 Group 2 기본 진동 속도 한계(mm/s RMS) 및 구간 비율(A/B: 1.4, B/C: 2.8, C/D: 4.5)
ZONE_LIMIT_DEFAULT = 4.5
ZONE_GOOD_RATIO = 1.4 / 4.5
ZONE_CAUTION_RATIO = 2.8 / 4.5
ZONE_TEXT = {"good": "양호", "caution": "주의", "warn": "경고", "over": "위험"}


def zone_bounds(limit: Any, good: Any = None, caution: Any = None) -> dict[str, Any]:
    """장치별 진동 한계값으로부터 4단계 평가 구간 경계(mm/s RMS)를 계산한다.

    Args:
        limit: 위험(over) 경계값(mm/s RMS). 유효하지 않거나 0 이하이면 4.5 mm/s를 사용한다.
        good: 사용자 지정 양호/주의 경계값(mm/s RMS, 선택).
        caution: 사용자 지정 주의/경고 경계값(mm/s RMS, 선택).

    Returns:
        `{"good": float, "caution": float, "limit": float, "custom": bool}` 딕셔너리.
        `0 < good < caution < limit`을 만족할 때만 사용자 정의(`custom=True`)로 채택한다.
    """
    try:
        limit_val = float(limit)
    except (TypeError, ValueError):
        limit_val = ZONE_LIMIT_DEFAULT
    if not limit_val > 0:
        limit_val = ZONE_LIMIT_DEFAULT
    try:
        good_val, caution_val = float(good), float(caution)
        # 단조 증가 조건(0 < good < caution < limit)을 만족해야 커스텀 경계로 인정한다.
        custom = 0 < good_val < caution_val < limit_val
    except (TypeError, ValueError):
        custom = False
        good_val = caution_val = 0.0
    if not custom:
        # 커스텀 경계가 없거나 유효하지 않으면 ISO 20816-3 비율로 비례 산출한다.
        good_val = limit_val * ZONE_GOOD_RATIO
        caution_val = limit_val * ZONE_CAUTION_RATIO
    return {"good": good_val, "caution": caution_val, "limit": limit_val, "custom": custom}


def zone_of(value: float, zones: dict[str, Any]) -> str:
    """진동 속도 RMS(mm/s) 값을 `zone_bounds` 결과와 비교해 등급 코드를 반환한다.

    Args:
        value: 평가 대상 진동 속도 RMS(mm/s).
        zones: `zone_bounds()`가 반환한 경계 딕셔너리.

    Returns:
        `'over'`(위험), `'warn'`(경고), `'caution'`(주의), `'good'`(양호) 중 하나.
    """
    val = float(value)
    if val >= zones["limit"]:
        return "over"
    if val >= zones["caution"]:
        return "warn"
    if val >= zones["good"]:
        return "caution"
    return "good"
