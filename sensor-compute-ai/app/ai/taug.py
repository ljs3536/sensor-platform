"""시계열/스펙트럼 가상 이상 증강 (ai_server_ultrasonic/taug.py 이식)."""

from __future__ import annotations

import random

import numpy as np


def identity(x, _=None):
    return x


def flip(x, _=None):
    return np.ascontiguousarray(x[:, ::-1, :])


def jitter(x, sigma=0.03):
    return x + np.random.normal(loc=0.0, scale=sigma, size=x.shape)


def scailing(x, sigma=0.1):
    factor = np.random.normal(loc=1.0, scale=sigma, size=(x.shape[0], x.shape[2]))
    return np.multiply(x, factor[:, np.newaxis, :])


def magnitude_warp(x, sigma=0.2):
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
            if not np.isfinite(end_val) or abs(end_val) < 1e-6:
                ret[i, :, dim] = pat[:, dim]
                continue
            scale = (x.shape[1] - 1) / end_val
            ret[i, :, dim] = np.interp(orig_steps, np.clip(scale * tw, 0, x.shape[1] - 1), pat[:, dim]).T
    return ret


def window_slice(x, reduce_ratio=0.1):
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
    def __init__(self, n, m):
        self.n = n
        self.m = m
        self.augment_list = augment_list()

    def __call__(self, img):
        ops = random.choices(self.augment_list, k=self.n)
        for op, minval, maxval in ops:
            val = (float(self.m) / 10.0) * float(maxval - minval) + minval
            img = op(img, val)
        return img
