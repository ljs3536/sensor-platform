"""One-class ProtoNet 학습용 Dataset 및 KAERI BatchSampler (ai_server_ultrasonic 이식)."""

from __future__ import annotations

import numpy as np
import torch


def normalize_data(data):
    min_vals = data.min()
    max_vals = data.max()
    denom = max_vals - min_vals
    if denom == 0:
        return np.zeros_like(data)
    return (data - min_vals) / denom


class LeakDataset(torch.utils.data.Dataset):
    def __init__(self, data, labels, normalize=True, transforms=None):
        self.data = data
        self.labels = labels
        self.normalize = normalize
        self.transforms = transforms

    def __len__(self):
        return len(self.data)

    def __getitem__(self, i):
        data = self.data[i]
        label = self.labels[i]
        if label < 0 and self.transforms is not None:
            data = self.transforms(data[None, :, None]).squeeze().astype(np.float32)
        if self.normalize:
            data = normalize_data(data)
        return {"data": data.squeeze(), "label": label}


class KAERIBatchSampler:
    def __init__(self, labels, n_support=5, n_query=8, n_iters=50):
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
        for _ in range(self.n_iters):
            selected_cls = np.random.choice(self.cls_types[self.cls_types > 0])
            positive_idx = np.random.choice(self.idxs[selected_cls], self.n_support + self.n_query, replace=False)
            negative_idx = np.random.choice(self.idxs[-selected_cls], self.n_query, replace=False)
            yield np.concatenate([positive_idx, negative_idx], dtype=int)

    def __len__(self):
        return self.n_iters
