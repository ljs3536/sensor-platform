"""초음파 AI One-Class ProtoNet 학습 서브프로세스 워커 (`--stdin` JSONL 프로토콜, POSIX `nice +10`).

역할 및 책임:
- 정상 초음파 320빈 스펙트럼 목록을 고정 시드(`SPLIT_SEED=42`)로 학습/검증 분할한 뒤,
  `RandAugment` 가상 이상 증강 + `KAERIBatchSampler` 기반 PyTorch Lightning One-Class ProtoNet을 학습한다.
- 학습 완료 후 학습 집합의 평균 임베딩(`prototype`)을 산출하고 검증 집합 거리 분포로부터
  이상 판정 임계치(`threshold = max(P99.9*1.3, max*1.3, mean + 6*std)`)를 계산한다.
- `save_model_pair()`로 `.ckpt`와 `_prototype.npy`를 원자적으로 저장한 뒤 결과 통계를 JSONL로 응답한다.
- 추론·API 지연 보호를 위해 POSIX `os.nice(10)`과 `OMP_NUM_THREADS`(기본 2) CPU 제한을 적용한다.

주요 연동 대상:
- `app.ai.worker_pool.WorkerPool`, `app.ai.dataset`, `app.ai.loss`, `app.ai.model_io`,
  `app.ai.model_ultrasonic_cnn`, `app.ai.taug`, PyTorch / PyTorch Lightning, NumPy.
"""

from __future__ import annotations

import argparse
import json
import logging
import os
import random
import re
import sys
import warnings

warnings.filterwarnings("ignore")
logging.getLogger("lightning.pytorch").setLevel(logging.ERROR)
logging.getLogger("pytorch_lightning").setLevel(logging.ERROR)

# 아키텍처 2.2: 학습 워커 CPU 우선순위 하향(nice +10) 및 스레드 제한(OMP_NUM_THREADS=2)
if hasattr(os, "nice"):
    try:
        os.nice(10)
    except OSError:
        pass

import lightning.pytorch as pl
import numpy as np
import torch

_TORCH_THREADS = int(os.environ.get("OMP_NUM_THREADS", "2") or 2)
if _TORCH_THREADS > 0:
    torch.set_num_threads(_TORCH_THREADS)

from app.ai.dataset import KAERIBatchSampler, LeakDataset
from app.ai.loss import euclidean_dist
from app.ai.model_io import save_model_pair
from app.ai.model_ultrasonic_cnn import Classifier
from app.ai.taug import RandAugment

_SAFE_LOCATION = re.compile(r"^[A-Za-z0-9_.\-]{1,64}$")
EXPECTED_BINS = 320
MIN_SAMPLES = 5
MIN_VAL = 4
MAX_VAL = 50
SPLIT_SEED = 42


def parse_signal_text(text: str) -> np.ndarray:
    """파이프(`|`)로 구분된 320개 학습 스펙트럼 문자열을 `float32[320]` 배열로 파싱·검증한다."""
    parts = [p.strip() for p in str(text).split("|") if p.strip() != ""]
    arr = np.asarray([float(p) for p in parts], dtype=np.float32)
    if arr.size == 0 or not np.isfinite(arr).all():
        raise ValueError("학습 데이터에 비어 있거나 유효하지 않은 값(NaN/Inf)이 있습니다")
    if arr.size != EXPECTED_BINS:
        raise ValueError(f"학습 데이터 길이는 {EXPECTED_BINS}개여야 합니다 (현재 {arr.size}개)")
    return arr


def split_train_val(signals: np.ndarray) -> tuple[np.ndarray, np.ndarray]:
    """정상 신호 배열을 재현 가능한 고정 시드(`SPLIT_SEED=42`)로 학습/검증(약 20%, 4~50건) 분할한다."""
    n = len(signals)
    # 검증 건수는 최소 1건, 가능하면 4~50건 범위의 약 20%로 맞추되 학습용 최소 2건을 보장한다.
    n_val = max(1, min(MAX_VAL, max(MIN_VAL, int(round(n * 0.2))), n // 2, n - 2))
    order = np.random.RandomState(SPLIT_SEED).permutation(n)
    return signals[order[n_val:]], signals[order[:n_val]]


def calc_threshold(val_scores: np.ndarray) -> float:
    """검증 정상 점수 분포로부터 보수적 이상 판정 임계치(`max(P99.9*1.3, max*1.3, mean+6σ)`)를 산출한다."""
    arr = np.asarray(val_scores, dtype=np.float64)
    return float(
        max(
            np.percentile(arr, 99.9) * 1.3,
            np.max(arr) * 1.3,
            np.mean(arr) + 6.0 * np.std(arr),
        )
    )


class BaseTrainer(pl.LightningModule):
    """One-Class ProtoNet 에피소드 학습용 PyTorch Lightning 모듈.

    정상 Query 임베딩은 프로토타입에 가까워지도록(`d^{+1}` 최소화),
    가상 이상 Query 임베딩은 프로토타입에서 멀어지도록(`d^{-1}` 최소화) 대조 손실을 최적화한다.
    """

    def __init__(self, n_filters, n_support, n_query, n, m, lr, normal_signals):
        """CNN 백본(`Classifier`), `RandAugment(n, m)`, 에피소드 크기 및 정상 학습 신호를 초기화한다."""
        super().__init__()
        self.n_filters = n_filters
        self.n_support = n_support
        self.n_query = n_query
        self.lr = lr
        self.model = Classifier(n_filters=self.n_filters)
        self.transforms = RandAugment(n=n, m=m)
        self.normal_signals = np.asarray(normal_signals, dtype=np.float32)

    def train_dataloader(self):
        """정상 신호(+1)와 가상 이상 증강 대상 복제본(-1)을 묶은 에피소드 DataLoader를 구성한다."""
        normal_data = self.normal_signals
        labels = np.array([1] * len(normal_data), dtype=int)
        labels = np.concatenate([labels, -labels])
        data = np.concatenate([normal_data, normal_data.copy()])
        dataset = LeakDataset(data=data, labels=labels, transforms=self.transforms, normalize=False)
        sampler = KAERIBatchSampler(labels=labels, n_support=self.n_support, n_query=self.n_query, n_iters=20)
        return torch.utils.data.DataLoader(dataset, num_workers=0, batch_sampler=sampler, pin_memory=False)

    def configure_optimizers(self):
        """AdamW 옵티마이저와 `T_0=25` 주기 `CosineAnnealingWarmRestarts` 스케줄러를 반환한다."""
        optimizer = torch.optim.AdamW(self.model.parameters(), self.lr)
        scheduler = torch.optim.lr_scheduler.CosineAnnealingWarmRestarts(optimizer=optimizer, T_0=25)
        return [optimizer], [scheduler]

    def training_step(self, data, _idx):
        """Support 평균 프로토타입 대비 정상 Query(`d`)·가상 이상 Query(`1/d`) 거리 손실 합을 계산한다."""
        signals, _labels = data["data"], data["label"]
        logits = self.model(signals)
        support_logits = logits[: self.n_support]
        prototypes = support_logits.mean(0)
        query_logits = logits[self.n_support :]
        dists = euclidean_dist(query_logits, prototypes).clamp(min=1e-6)
        # query_labels=0(정상): 지수 +1 -> 거리 축소, query_labels=1(가상 이상): 지수 -1 -> 거리 확대
        query_labels = torch.LongTensor([0] * self.n_query + [1] * self.n_query).to(signals.device)
        return (dists ** (1 - 2 * query_labels)).sum()


def main() -> None:
    """`--stdin` JSONL 루프로 학습 요청을 받아 모델 학습·임계치 산출·원자적 파일 저장 후 결과를 출력한다."""
    parser = argparse.ArgumentParser()
    parser.add_argument("--stdin", action="store_true")
    parser.parse_args()

    while True:
        line = sys.stdin.readline()
        if not line:
            break
        try:
            payload = json.loads(line)
            # 학습 재현성을 위해 매 요청마다 Python/NumPy/PyTorch 난수 시드를 42로 고정한다.
            random.seed(42)
            np.random.seed(42)
            torch.manual_seed(42)

            location = str(payload["location"] or "").strip()
            if not _SAFE_LOCATION.match(location) or ".." in location or location.startswith("."):
                raise ValueError("유효하지 않은 location 형식입니다")
            sensor_data_list = payload["sensorData"]
            save_url = payload.get("saveUrl")
            if not save_url:
                raise ValueError("saveUrl(모델 저장 폴더)이 필요합니다")

            def _opt_int(key: str, default: int) -> int:
                v = payload.get(key)
                return default if v is None or v == "" else int(v)

            def _opt_float(key: str, default: float) -> float:
                v = payload.get(key)
                return default if v is None or v == "" else float(v)

            n_filters = _opt_int("nFilters", 20)
            n_support = _opt_int("nSupport", 5)
            n_query = _opt_int("nQuery", 8)
            lr = _opt_float("lr", 5.0e-05)
            max_epochs = _opt_int("epochs", 20)
            if min(n_filters, n_support, n_query, max_epochs) < 1 or not (0 < lr < 1):
                raise ValueError("nFilters·nSupport·nQuery·epochs는 1 이상, lr은 0과 1 사이여야 합니다")

            os.makedirs(save_url, exist_ok=True)
            ckpt_path = os.path.join(save_url, f"{location}.ckpt")
            proto_path = os.path.join(save_url, f"{location}_prototype.npy")

            raw_signals = np.asarray([parse_signal_text(x) for x in sensor_data_list], dtype=np.float32)
            if len(raw_signals) < MIN_SAMPLES:
                raise ValueError(f"기준값을 정하려면 정상 데이터가 최소 {MIN_SAMPLES}건 필요합니다. (현재 {len(raw_signals)}건)")

            train_signals, val_signals = split_train_val(raw_signals)
            required_samples = n_support + n_query
            fit_signals = train_signals
            # 학습 샘플 수가 에피소드 요구치(n_support + n_query)보다 적으면 타일링으로 보충한다.
            if len(fit_signals) < required_samples:
                repeat_count = (required_samples // len(fit_signals)) + 1
                fit_signals = np.tile(fit_signals, (repeat_count, 1))

            model = BaseTrainer(
                n_filters=n_filters,
                n_support=n_support,
                n_query=n_query,
                n=7,
                m=6,
                lr=lr,
                normal_signals=fit_signals,
            )
            trainer = pl.Trainer(
                logger=False,
                max_epochs=max_epochs,
                accelerator="cpu",
                devices=1,
                deterministic=True,
                enable_checkpointing=False,
                enable_progress_bar=False,
                enable_model_summary=False,
            )
            trainer.fit(model)

            # 학습 집합 전체의 평균 임베딩을 프로토타입으로 확정하고 검증 집합 L2 거리 분포를 평가한다.
            model.eval()
            with torch.no_grad():
                train_emb = model.model(torch.from_numpy(train_signals).float())
                prototype = train_emb.mean(0).detach().cpu()
                if prototype.ndim == 1:
                    prototype = prototype.unsqueeze(0)
                val_emb = model.model(torch.from_numpy(val_signals).float())
                val_scores = torch.norm(val_emb.cpu() - prototype, dim=1).numpy().astype(np.float64)

            if not np.isfinite(val_scores).all() or not np.isfinite(prototype.numpy()).all():
                raise ValueError("검증 점수나 prototype에 유효하지 않은 값(NaN/Inf)이 있어 모델을 저장하지 않습니다")
            threshold = calc_threshold(val_scores)
            if not np.isfinite(threshold) or threshold <= 0:
                raise ValueError("검증 점수로 유효한 임계치를 계산할 수 없습니다")

            # 검증을 통과한 모델만 임시 파일 + os.replace로 원자적 저장한다.
            save_model_pair(
                {"state_dict": model.state_dict(), "n_filters": n_filters, "location": location},
                ckpt_path,
                prototype.numpy(),
                proto_path,
            )

            scores = [float(s) for s in val_scores]
            result = {
                "ok": True,
                "location": location,
                "count": len(scores),
                "trainCount": int(len(train_signals)),
                "valCount": int(len(val_signals)),
                "scores": scores,
                "min": float(np.min(val_scores)),
                "max": float(np.max(val_scores)),
                "mean": float(np.mean(val_scores)),
                "std": float(np.std(val_scores)),
                "threshold": threshold,
            }
            print(json.dumps(result, ensure_ascii=False), flush=True)
        except Exception as exc:
            print(json.dumps({"ok": False, "error": str(exc)}, ensure_ascii=False), flush=True)


if __name__ == "__main__":
    main()
