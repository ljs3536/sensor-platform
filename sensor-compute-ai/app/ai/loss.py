"""유클리드 거리 함수 (ai_server_ultrasonic 이식)."""

from __future__ import annotations


def euclidean_dist(query_samples, prototype):
    dists = (query_samples - prototype) ** 2
    return (dists.sum(1) + 1e-12).sqrt()
