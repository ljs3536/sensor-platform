"""실시간 스펙트럼 그래프 포인트 다운샘플링 및 JSON 경량화 (web_db/src/view_pack.py 이식)."""

from __future__ import annotations

import math
from typing import Any

import numpy as np


def _clean(values: Any) -> np.ndarray:
    arr = np.asarray(values, dtype=np.float64)
    if arr.size == 0:
        return arr
    return np.where(np.isfinite(arr), arr, 0.0)


def _rounded(values: Any) -> list[float]:
    out: list[float] = []
    for value in values:
        v = float(value)
        if v == 0.0:
            out.append(0.0)
            continue
        digits = max(6, 6 - int(math.floor(math.log10(abs(v)))))
        out.append(round(v, digits))
    return out


def _rounded_x(values: Any) -> list[float]:
    return [float(f"{float(value):.12g}") for value in values]


def envelope_index(values: Any, limit: int = 16384) -> np.ndarray:
    data = _clean(values)
    count = data.size
    if count <= limit:
        return np.arange(count)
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
    data = _clean(values)
    if data.size == 0:
        return []
    return _rounded_x(data[index]) if x_axis else _rounded(data[index])
