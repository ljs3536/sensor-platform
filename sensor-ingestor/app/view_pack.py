"""실시간 스펙트럼 그래프 포인트 다운샘플링(민·맥스 포락선) 및 JSON 경량화 모듈 (`web_db/src/view_pack.py` 이식).

역할 및 책임:
- 대용량 파형/스펙트럼 배열을 UI 전송 상한(`limit`) 이내로 축소하되, 각 구간의 최솟값·최댓값
  인덱스를 보존해 피크 누락을 방지한다.
- X축(주파수/시간)과 Y축(진폭/PSD)을 서로 다른 정밀도 규칙으로 반올림해 JSON 페이로드 크기를 줄인다.

주요 연동 대상:
- `app.ingestor_service`(초음파 실시간 뷰 스냅샷 생성), NumPy.
"""

from __future__ import annotations

import math
from typing import Any

import numpy as np


def _clean(values: Any) -> np.ndarray:
    """NaN/Inf 등 유한하지 않은 값을 0.0으로 치환한 `float64` 배열을 반환한다.

    Args:
        values: 숫자 시퀀스 또는 NumPy 배열.

    Returns:
        유한한 값만 포함하는 `float64` NumPy 배열.
    """
    arr = np.asarray(values, dtype=np.float64)
    if arr.size == 0:
        return arr
    return np.where(np.isfinite(arr), arr, 0.0)


def _rounded(values: Any) -> list[float]:
    """화면 전송용 Y축 값을 경량화한다(소수 6자리와 유효숫자 7자리 중 더 정밀한 쪽 적용).

    목적은 JSON 직렬화 크기(네트워크 전송량) 절감이며, PSD처럼 0.0000005보다 작은 양수가
    고정 소수 6자리 반올림으로 0이 되어 로그 축에서 누락되는 현상을 방지한다.

    Args:
        values: Y축 수치 시퀀스.

    Returns:
        JSON 직렬화에 적합한 Python `float` 리스트.
    """
    out: list[float] = []
    for value in values:
        v = float(value)
        if v == 0.0:
            out.append(0.0)
            continue
        # 1e-6 미만의 미소 값도 유효숫자 7자리를 유지하도록 동적 소수 자릿수 계산
        digits = max(6, 6 - int(math.floor(math.log10(abs(v)))))
        out.append(round(v, digits))
    return out


def _rounded_x(values: Any) -> list[float]:
    """화면 전송용 X축 값(시간 ms, 주파수 kHz/Hz)을 유효숫자 12자리로 정리한다.

    X축 좌표는 툴팁·커서 정확도가 중요하므로 부동소수점 이진 오차 꼬리만 제거한다.

    Args:
        values: X축 수치 시퀀스.

    Returns:
        유효숫자 12자리로 정규화된 Python `float` 리스트.
    """
    return [float(f"{float(value):.12g}") for value in values]


def envelope_index(values: Any, limit: int = 16384) -> np.ndarray:
    """민·맥스 포락선(min-max envelope) 방식으로 다운샘플링할 대표 인덱스 배열을 선택한다.

    데이터 길이가 `limit` 이하이면 전체 인덱스를 그대로 반환하고, 초과하면 `limit // 2`개 버킷으로
    분할해 각 버킷의 최솟값·최댓값 인덱스를 시간/주파수 순으로 유지해 피크 손실을 막는다.

    Args:
        values: 다운샘플링 기준이 되는 Y축 데이터 배열.
        limit: 반환할 최대 포인트 개수(기본 16,384).

    Returns:
        오름차순으로 선택된 정수 인덱스 NumPy 배열.
    """
    data = _clean(values)
    count = data.size
    if count <= limit:
        return np.arange(count)
    # 버킷당 최대 2개(min, max)를 고르므로 전체 버킷 수는 limit // 2
    buckets = max(1, limit // 2)
    edges = np.linspace(0, count, buckets + 1).astype(int)
    chosen: list[int] = []
    for start, stop in zip(edges[:-1], edges[1:]):
        if stop <= start:
            continue
        segment = data[start:stop]
        low = start + int(np.argmin(segment))
        high = start + int(np.argmax(segment))
        # X축 단조 증가 순서를 유지하도록 더 앞선 인덱스부터 추가
        if low > high:
            low, high = high, low
        chosen.append(low)
        if high != low:
            chosen.append(high)
    return np.asarray(chosen, dtype=int)


def take(values: Any, index: np.ndarray, x_axis: bool = False) -> list[float]:
    """선택된 인덱스에 해당하는 값만 추출해 화면 전송용 반올림 리스트로 반환한다.

    Args:
        values: 원본 수치 시퀀스.
        index: `envelope_index()` 등으로 계산한 인덱스 배열.
        x_axis: True이면 X축 정밀도 규칙(`_rounded_x`), False이면 Y축 규칙(`_rounded`) 적용.

    Returns:
        JSON 전송용 Python `float` 리스트.
    """
    data = _clean(values)
    if data.size == 0:
        return []
    return _rounded_x(data[index]) if x_axis else _rounded(data[index])
