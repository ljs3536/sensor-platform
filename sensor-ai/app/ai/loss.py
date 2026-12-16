"""One-Class ProtoNet 임베딩 공간 유클리드 거리 계산 유틸리티.

역할 및 책임:
- 쿼리 스펙트럼 임베딩 벡터와 정상 클래스 프로토타입(평균 임베딩) 간의 L2 유클리드 거리를
  수치 안정성(`+1e-12`)을 보장하며 계산한다.

주요 연동 대상:
- `app.ai.worker_train.BaseTrainer.training_step`, PyTorch Tensor.
"""

from __future__ import annotations


def euclidean_dist(query_samples, prototype):
    """쿼리 임베딩 배치(`query_samples`)와 중심 프로토타입(`prototype`) 간의 L2 유클리드 거리를 반환한다.

    0에서 제곱근 미분 발산(NaN 그래디언트)을 막기 위해 제곱합에 `1e-12` 엡실론을 더한다.
    """
    dists = (query_samples - prototype) ** 2
    return (dists.sum(1) + 1e-12).sqrt()
