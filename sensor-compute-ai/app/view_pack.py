"""그래프 응답 JSON 경량화 및 min-max 엔벨로프 다운샘플링 유틸리티.

역할 및 책임:
- 대용량 파형·스펙트럼 배열을 프론트엔드 차트 렌더링용 JSON으로 직렬화할 때
  피크 손실 없이 포인트 수를 `limit`(기본 16,384) 이하로 줄이는 min-max 엔벨로프 인덱싱을 제공한다.
- NaN/Inf 값을 0으로 정제하고 유효숫자 기반 반올림을 적용해 HTTP 응답 크기를 줄인다.

주요 연동 대상:
- `app.analysis_curves`(진동 RAW/FFT/PSD/gN/SRSS 곡선 패킹),
  `app.vibration_service`(초음파 스펙트럼 패킹), NumPy.
"""

from __future__ import annotations

import math
from typing import Any

import numpy as np


def _clean(values: Any) -> np.ndarray:
    """입력을 `float64` 배열로 변환하고 NaN/Inf 등 비유한 값을 0.0으로 치환한다."""
    arr = np.asarray(values, dtype=np.float64)
    if arr.size == 0:
        return arr
    return np.where(np.isfinite(arr), arr, 0.0)


def _rounded(values: Any) -> list[float]:
    """Y축 값 목록을 크기(magnitude)에 따라 최소 소수 6자리·유효숫자 6자리 수준으로 반올림한다."""
    out: list[float] = []
    for value in values:
        v = float(value)
        if v == 0.0:
            out.append(0.0)
            continue
        # 아주 작은 값(예: µg/PSD 밀도)도 유효숫자 6자리가 유지되도록 소수 자릿수를 동적 계산한다.
        digits = max(6, 6 - int(math.floor(math.log10(abs(v)))))
        out.append(round(v, digits))
    return out


def _rounded_x(values: Any) -> list[float]:
    """X축(시간/주파수) 값 목록을 12자리 유효숫자로 정리해 JSON 직렬화 오차를 줄인다."""
    return [float(f"{float(value):.12g}") for value in values]


def envelope_index(values: Any, limit: int = 16384) -> np.ndarray:
    """피크(최솟값·최댓값)를 보존하면서 시계열/스펙트럼을 최대 `limit`개 이하로 축소할 인덱스를 산출한다.

    Args:
        values: Y축 수치 배열.
        limit: 반환할 최대 샘플 수(기본 16,384; 버킷당 min/max 2점을 뽑으므로 버킷 수는 `limit // 2`).

    Returns:
        원본 순서(오름차순)가 유지된 선택 인덱스 `int` 배열.
    """
    data = _clean(values)
    count = data.size
    if count <= limit:
        return np.arange(count)
    # 전체 구간을 limit//2개 버킷으로 나누어 각 버킷의 최소·최대 지점을 시간/주파수 순으로 추출한다.
    buckets = max(1, limit // 2)
    edges = np.linspace(0, count, buckets + 1).astype(int)
    chosen: list[int] = []
    for start, stop in zip(edges[:-1], edges[1:]):
        if stop <= start:
            continue
        segment = data[start:stop]
        low = start + int(np.argmin(segment))
        high = start + int(np.argmax(segment))
        if low > high:
            low, high = high, low
        chosen.append(low)
        if high != low:
            chosen.append(high)
    return np.asarray(chosen, dtype=int)


def take(values: Any, index: np.ndarray, x_axis: bool = False) -> list[float]:
    """지정된 인덱스의 값을 추출해 축 성격(`x_axis`)에 맞게 반올림한 Python float 리스트로 반환한다."""
    data = _clean(values)
    if data.size == 0:
        return []
    return _rounded_x(data[index]) if x_axis else _rounded(data[index])


def pack_pair(x_values: Any, y_values: Any) -> tuple[list[float], list[float]]:
    """(X, Y) 쌍에 Y축 기준 min-max 엔벨로프 다운샘플링과 반올림을 일괄 적용한다.

    Args:
        x_values: X축 배열(시간 ms 또는 주파수 kHz).
        y_values: Y축 배열(진폭·PSD 밀도 등).

    Returns:
        `(패킹된 X 리스트, 패킹된 Y 리스트)` 튜플.
    """
    y_data = _clean(y_values)
    x_data = _clean(x_values)
    count = min(x_data.size, y_data.size)
    if count == 0:
        return [], []
    index = envelope_index(y_data[:count])
    return take(x_data[:count], index, x_axis=True), take(y_data[:count], index)
