"""One-Class ProtoNet 초음파 이상 탐지 학습용 PyTorch Dataset 및 에피소드 배치 샘플러.

역할 및 책임:
- 정상 초음파 스펙트럼(양성 라벨 `> 0`)과 `RandAugment` 증강으로 합성한 가상 이상 스펙트럼(음성 라벨 `< 0`)을
  함께 공급하는 `LeakDataset`을 제공한다.
- 매 이터레이션마다 Support(`n_support`개 정상) + Query(`n_query`개 정상 + `n_query`개 가상 이상)로
  구성된 에피소드 배치를 생성하는 `KAERIBatchSampler`를 제공한다.

주요 연동 대상:
- `app.ai.worker_train.BaseTrainer`, `app.ai.taug.RandAugment`, PyTorch DataLoader, NumPy.
"""

from __future__ import annotations

import numpy as np
import torch


def normalize_data(data):
    """입력 스펙트럼 배열을 `[0, 1]` 범위로 Min-Max 정규화한다(상수 배열이면 0 배열 반환)."""
    min_vals = data.min()
    max_vals = data.max()
    denom = max_vals - min_vals
    if denom == 0:
        return np.zeros_like(data)
    return (data - min_vals) / denom


class LeakDataset(torch.utils.data.Dataset):
    """정상 스펙트럼(`label > 0`)과 증강 기반 가상 이상 스펙트럼(`label < 0`)을 공급하는 Dataset."""

    def __init__(self, data, labels, normalize=True, transforms=None):
        """스펙트럼 배열, 양성/음성 라벨, 정규화 여부, 가상 이상용 증강 파이프라인을 초기화한다."""
        self.data = data
        self.labels = labels
        self.normalize = normalize
        self.transforms = transforms

    def __len__(self):
        """전체 샘플(정상 + 복제된 가상 이상 후보) 개수를 반환한다."""
        return len(self.data)

    def __getitem__(self, i):
        """인덱스 `i`의 스펙트럼을 반환하며, 음성 라벨(`< 0`)이면 가상 이상 증강(`transforms`)을 적용한다."""
        data = self.data[i]
        label = self.labels[i]
        # 음성 라벨(가상 이상 샘플)에만 (1, seq_len, 1) 형태로 변환해 시계열 증강을 적용한다.
        if label < 0 and self.transforms is not None:
            data = self.transforms(data[None, :, None]).squeeze().astype(np.float32)
        if self.normalize:
            data = normalize_data(data)
        return {"data": data.squeeze(), "label": label}


class KAERIBatchSampler:
    """One-Class ProtoNet 에피소드 학습용 배치 샘플러.

    매 스텝마다 `[정상 Support(n_support) | 정상 Query(n_query) | 가상 이상 Query(n_query)]`
    순서의 인덱스 배치를 비복원 추출로 생성한다.
    """

    def __init__(self, labels, n_support=5, n_query=8, n_iters=50):
        """클래스별 인덱스 맵을 구축하고 에피소드 크기(`n_support`, `n_query`, `n_iters`)를 설정한다."""
        np.random.seed(42)
        self.labels = labels
        self.n_way = 1
        self.n_support = n_support
        self.n_query = n_query
        self.n_iters = n_iters
        self.cls_types, self.n_per_cls = np.unique(self.labels, return_counts=True)
        self.idxs = {label.item(): [] for label in self.cls_types}
        for idx, label in enumerate(self.labels):
            self.idxs[label].append(idx)

    def __iter__(self):
        """에포크당 `n_iters`개의 `(n_support + 2 * n_query)` 크기 인덱스 배열을 순차 생성한다."""
        for _ in range(self.n_iters):
            selected_cls = np.random.choice(self.cls_types[self.cls_types > 0])
            # 앞부분(n_support + n_query)은 정상 샘플, 뒷부분(n_query)은 가상 이상 샘플로 배치한다.
            positive_idx = np.random.choice(self.idxs[selected_cls], self.n_support + self.n_query, replace=False)
            negative_idx = np.random.choice(self.idxs[-selected_cls], self.n_query, replace=False)
            yield np.concatenate([positive_idx, negative_idx], dtype=int)

    def __len__(self):
        """에포크당 이터레이션(배치) 수를 반환한다."""
        return self.n_iters
