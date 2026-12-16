"""One-Class 초음파 학습을 위한 시계열/스펙트럼 가상 이상 증강(RandAugment) 모듈.

역할 및 책임:
- 정상 데이터만으로 One-Class ProtoNet을 학습할 때 음성(가상 이상) 쿼리를 합성하기 위해
  7종 1D 신호 변형 연산(`flip`, `jitter`, `scailing`, `magnitude_warp`, `time_warp`,
  `window_slice`, `window_warp`)과 이를 무작위 조합하는 `RandAugment(n, m)`을 제공한다.
- 모든 변형 함수는 3차원 텐서 형태 `[N, L, C]` 입력을 받아 동일 형상으로 반환한다.

주요 연동 대상:
- `app.ai.worker_train.BaseTrainer`, `app.ai.dataset.LeakDataset`, NumPy, SciPy(`CubicSpline`).
"""

from __future__ import annotations

import random

import numpy as np


def identity(x, _=None):
    """입력을 변경하지 않고 그대로 반환하는 항등 증강."""
    return x


def flip(x, _=None):
    """시퀀스(주파수 빈) 축을 좌우 반전시켜 연속 메모리 배열로 반환한다."""
    return np.ascontiguousarray(x[:, ::-1, :])


def jitter(x, sigma=0.03):
    """평균 0, 표준편차 `sigma`인 가우시안 노이즈를 가산한다."""
    return x + np.random.normal(loc=0.0, scale=sigma, size=x.shape)


def scailing(x, sigma=0.1):
    """채널별 무작위 스칼라 배율(`N(1, sigma)`)을 곱해 전체 진폭 스케일을 왜곡한다."""
    factor = np.random.normal(loc=1.0, scale=sigma, size=(x.shape[0], x.shape[2]))
    return np.multiply(x, factor[:, np.newaxis, :])


def magnitude_warp(x, sigma=0.2):
    """4개 매듭점(knot)의 3차 스플라인(`CubicSpline`) 곡선을 곱해 진폭 포락선을 부드럽게 왜곡한다."""
    from scipy.interpolate import CubicSpline

    knot = 4
    orig_steps = np.arange(x.shape[1])
    random_warps = np.random.normal(loc=1.0, scale=sigma, size=(x.shape[0], knot + 2, x.shape[2]))
    warp_steps = (np.ones((x.shape[2], 1)) * (np.linspace(0, x.shape[1] - 1.0, num=knot + 2))).T
    ret = np.zeros_like(x)
    for i, pat in enumerate(x):
        warper = np.array([CubicSpline(warp_steps[:, dim], random_warps[i, :, dim])(orig_steps) for dim in range(x.shape[2])]).T
        ret[i] = pat * warper
    return ret


def time_warp(x, sigma=0.2):
    """3차 스플라인으로 시퀀스(주파수) 축 좌표를 비선형 신축한 뒤 선형 보간으로 리샘플링한다."""
    from scipy.interpolate import CubicSpline

    knot = 4
    orig_steps = np.arange(x.shape[1])
    random_warps = np.clip(np.random.normal(loc=1.0, scale=sigma, size=(x.shape[0], knot + 2, x.shape[2])), 0.2, 2.0)
    warp_steps = (np.ones((x.shape[2], 1)) * (np.linspace(0, x.shape[1] - 1.0, num=knot + 2))).T
    ret = np.zeros_like(x)
    for i, pat in enumerate(x):
        for dim in range(x.shape[2]):
            tw = CubicSpline(warp_steps[:, dim], warp_steps[:, dim] * random_warps[i, :, dim])(orig_steps)
            end_val = tw[-1]
            # 끝점이 0에 가깝거나 비유한하면 스케일 분모 발산을 피하기 위해 원본을 유지한다.
            if not np.isfinite(end_val) or abs(end_val) < 1e-6:
                ret[i, :, dim] = pat[:, dim]
                continue
            scale = (x.shape[1] - 1) / end_val
            ret[i, :, dim] = np.interp(orig_steps, np.clip(scale * tw, 0, x.shape[1] - 1), pat[:, dim]).T
    return ret


def window_slice(x, reduce_ratio=0.1):
    """시퀀스의 `1 - reduce_ratio` 비율 부분 구간을 무작위 절단한 뒤 원래 길이로 보간 확대한다."""
    ratio = 1.0 - reduce_ratio
    target_len = int(np.ceil(ratio * x.shape[1]))
    if target_len >= x.shape[1] or target_len < 2:
        return x
    starts = np.random.randint(low=0, high=x.shape[1] - target_len, size=(x.shape[0])).astype(int)
    ends = (target_len + starts).astype(int)
    ret = np.zeros_like(x)
    for i, pat in enumerate(x):
        for dim in range(x.shape[2]):
            ret[i, :, dim] = np.interp(
                np.linspace(0, target_len, num=x.shape[1]),
                np.arange(target_len),
                pat[starts[i] : ends[i], dim],
            ).T
    return ret


def window_warp(x, window_ratio=0.1, scales=(0.5, 2.0)):
    """임의 위치의 `window_ratio` 길이 구간만 0.5배 압축 또는 2.0배 신장한 뒤 전체 길이를 재보간한다."""
    warp_scales = np.random.choice(scales, x.shape[0])
    warp_size = int(np.ceil(window_ratio * x.shape[1]))
    if warp_size < 2 or warp_size >= x.shape[1] - 2:
        return x
    window_steps = np.arange(warp_size)
    window_starts = np.random.randint(low=1, high=x.shape[1] - warp_size - 1, size=(x.shape[0])).astype(int)
    window_ends = (window_starts + warp_size).astype(int)
    ret = np.zeros_like(x)
    for i, pat in enumerate(x):
        for dim in range(x.shape[2]):
            start_seg = pat[: window_starts[i], dim]
            window_seg = np.interp(
                np.linspace(0, warp_size - 1, num=max(2, int(warp_size * warp_scales[i]))),
                window_steps,
                pat[window_starts[i] : window_ends[i], dim],
            )
            end_seg = pat[window_ends[i] :, dim]
            warped = np.concatenate((start_seg, window_seg, end_seg))
            ret[i, :, dim] = np.interp(
                np.arange(x.shape[1]),
                np.linspace(0, x.shape[1] - 1.0, num=warped.size),
                warped,
            ).T
    return ret


def augment_list():
    """`RandAugment`가 샘플링할 `(변형 함수, 최소 강도, 최대 강도)` 7종 목록을 반환한다."""
    return [
        (flip, 0.0, 1.0),
        (jitter, 0.0, 0.24),
        (scailing, 0.0, 0.8),
        (magnitude_warp, 0.0, 1.6),
        (time_warp, 0.0, 1.6),
        (window_slice, 0.0, 0.8),
        (window_warp, 0.0, 0.8),
    ]


class RandAugment:
    """7종 시계열 증강 중 중복 허용 `n`개를 무작위 선택해 강도 `m`(0~10)으로 순차 적용하는 증강기."""

    def __init__(self, n, m):
        """적용 횟수 `n`과 강도 스케일 `m`(0~10 정규화)을 설정한다."""
        self.n = n
        self.m = m
        self.augment_list = augment_list()

    def __call__(self, img):
        """입력 `[1, L, 1]` 스펙트럼에 선택된 `n`개 증강 연산을 순차 적용해 반환한다."""
        ops = random.choices(self.augment_list, k=self.n)
        for op, minval, maxval in ops:
            val = (float(self.m) / 10.0) * float(maxval - minval) + minval
            img = op(img, val)
        return img
