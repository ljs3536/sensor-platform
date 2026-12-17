"""HOKO 이상 탐지 엔진(학습·추론) — 초음파(`ultra_hoko`)와 진동(`vib_hoko`) 공용.

입력은 진동 ProtoNet과 같은 채널 묶음 `[샘플][채널][값]`이다.
- 초음파: 채널 `["ULTRASONIC"]`, 값 = 패킷 1건의 320점 스펙트럼(M). `prepare_signal`이 512점으로 보간한다.
- 진동: 채널 `["PIEZO"]` 또는 `["X","Y","Z"]`, 값 = Java가 g로 환산하고 DC를 뺀 원시 파형.

채널마다 HokoAnomaly를 따로 학습하고(ai_server `diag_train.train_hoko`와 같은 학습 루프·스케일·정상 분포),
채널 임계치 = 검증 점수 `calc_threshold`. 판정 점수는 채널별 `점수/채널 임계치` 중 최댓값(배율)이고
모델 임계치는 1.0이다(진동 ProtoNet과 같은 규칙).
"""

from __future__ import annotations

import numpy as np
import torch

from app.ai.model_hoko import VERSION as HOKO_VERSION
from app.ai.model_hoko import HokoAnomaly, prepare_signal

ARCH_ULTRA_HOKO = "ultra_hoko"
ARCH_VIB_HOKO = "vib_hoko"
HOKO_ARCHES = (ARCH_ULTRA_HOKO, ARCH_VIB_HOKO)
BUNDLE_ARCH = "hoko"
MIN_LEN = 64
MAX_LEN = 131072
MIN_SAMPLES = 5
MIN_VAL = 4
MAX_VAL = 50
SPLIT_SEED = 42
CHUNK = 16


def parse_samples(sensor_data, channels) -> list[np.ndarray]:
    """`[샘플][채널][값]`을 채널별 `float32[n, L]`(보간 후)로 검증·변환한다."""
    if not isinstance(channels, list) or not channels or len(set(channels)) != len(channels):
        raise ValueError("channels(예: [\"ULTRASONIC\"], [\"PIEZO\"], [\"X\",\"Y\",\"Z\"])가 필요합니다")
    per_channel: list[list[np.ndarray]] = [[] for _ in channels]
    for sample in sensor_data:
        if not isinstance(sample, list) or len(sample) != len(channels):
            raise ValueError(f"HOKO 입력은 샘플마다 채널 {len(channels)}개여야 합니다")
        for idx, row in enumerate(sample):
            arr = np.asarray(row, dtype=np.float32)
            if arr.ndim != 1 or not (MIN_LEN <= arr.size <= MAX_LEN) or not np.isfinite(arr).all():
                raise ValueError(f"HOKO 입력 길이는 {MIN_LEN}~{MAX_LEN}이고 NaN/Inf가 없어야 합니다")
            per_channel[idx].append(prepare_signal(arr))
    out = []
    for rows in per_channel:
        if len({r.size for r in rows}) > 1:
            raise ValueError("HOKO 입력 길이가 샘플마다 다릅니다")
        out.append(np.stack(rows))
    return out


def split_indices(n: int) -> tuple[np.ndarray, np.ndarray]:
    """고정 시드로 학습/검증(약 20%, 4~50건) 인덱스를 나눈다(모든 채널 같은 분할)."""
    n_val = max(1, min(MAX_VAL, max(MIN_VAL, int(round(n * 0.2))), n // 2, n - 2))
    order = np.random.RandomState(SPLIT_SEED).permutation(n)
    return order[n_val:], order[:n_val]


def _envelopes(model: HokoAnomaly, signals: np.ndarray) -> torch.Tensor:
    with torch.no_grad():
        return torch.cat([model.envelopes(torch.from_numpy(signals[i:i + CHUNK])) for i in range(0, len(signals), CHUNK)])


def _scores(model: HokoAnomaly, env: torch.Tensor) -> np.ndarray:
    with torch.no_grad():
        return torch.cat([model.score(env[i:i + CHUNK]) for i in range(0, len(env), CHUNK)]).numpy().astype(np.float64)


def fit_channel(signals: np.ndarray, train_idx, val_idx, *, epochs: int, lr: float, batch_size: int, threshold_fn):
    """한 채널 HOKO 학습: 스케일 고정 → 다음 구간 예측 학습 → 정상 상태 분포(평균·표준편차) → 검증 점수·임계치."""
    torch.manual_seed(SPLIT_SEED)
    model = HokoAnomaly()
    env = _envelopes(model, signals)
    train_env = env[torch.from_numpy(np.asarray(train_idx))]
    val_env = env[torch.from_numpy(np.asarray(val_idx))]
    # 행별 표준화를 하지 않는다(진폭 변화도 이상으로 잡기 위해). 스케일은 학습 데이터로 한 번 정해 ckpt에 저장한다.
    model.scale.fill_(float(train_env.square().mean(dim=(1, 2)).sqrt().median().clamp_min(1e-6)))
    optimizer = torch.optim.AdamW(model.parameters(), lr=lr)
    bs = max(1, min(batch_size, len(train_env)))
    model.train()
    for _epoch in range(max(1, epochs)):
        order = torch.randperm(len(train_env))
        for start in range(0, len(train_env), bs):
            optimizer.zero_grad()
            loss = model.forecast_loss(train_env[order[start:start + bs]])
            if not torch.isfinite(loss):
                raise ValueError("HOKO 학습 손실이 NaN/Inf입니다. 학습 데이터를 확인해 주세요.")
            loss.backward()
            optimizer.step()
    model.eval()
    with torch.no_grad():
        base = torch.cat([model.representation(train_env[i:i + CHUNK]) for i in range(0, len(train_env), CHUNK)])
        model.base_mean.copy_(base.mean(0))
        model.base_std.copy_(base.std(0, unbiased=False) + 1e-6)
    val_scores = _scores(model, val_env)
    if not np.isfinite(val_scores).all():
        raise ValueError("HOKO 검증 점수에 NaN/Inf가 있습니다. 학습 데이터를 확인해 주세요.")
    threshold = float(threshold_fn(val_scores))
    if not np.isfinite(threshold) or threshold <= 0:
        raise ValueError("HOKO 검증 점수로 유효한 임계치를 계산할 수 없습니다")
    return model, val_scores, threshold


def train(payload: dict, ckpt_path: str, proto_path: str, *, epochs: int, lr: float, batch_size: int, threshold_fn, save_fn) -> dict:
    """채널별 HOKO 학습 후 ckpt 묶음 + `[C, 56]` 정상 상태 평균(npy)을 저장하고 결과 통계를 돌려준다."""
    arch = str(payload.get("arch") or "")
    channels = [str(c) for c in payload.get("channels") or []]
    signals = parse_samples(payload["sensorData"], channels)
    n = len(signals[0])
    if n < MIN_SAMPLES:
        raise ValueError(f"기준값을 정하려면 정상 데이터가 최소 {MIN_SAMPLES}건 필요합니다. (현재 {n}건)")
    train_idx, val_idx = split_indices(n)
    state_dicts, means, thresholds, ratios, raw = {}, [], {}, [], {}
    for ch, arr in zip(channels, signals):
        model, val_scores, thr = fit_channel(arr, train_idx, val_idx, epochs=epochs, lr=lr, batch_size=batch_size,
                                             threshold_fn=threshold_fn)
        state_dicts[ch] = model.state_dict()
        means.append(model.base_mean.detach().cpu().numpy())
        thresholds[ch] = thr
        raw[ch] = [float(v) for v in val_scores]
        ratios.append(val_scores / thr)
    combined = np.max(np.stack(ratios), axis=0)
    save_fn(
        {"arch": BUNDLE_ARCH, "modelArch": arch, "hokoVersion": HOKO_VERSION, "channels": channels,
         "length": int(signals[0].shape[1]), "state_dicts": state_dicts, "thresholds": thresholds,
         "location": payload.get("location")},
        ckpt_path,
        np.stack(means).astype(np.float32),
        proto_path,
    )
    return {
        "arch": arch,
        "count": int(len(combined)),
        "trainCount": int(len(train_idx)),
        "valCount": int(len(val_idx)),
        "scores": [float(v) for v in combined],
        "min": float(np.min(combined)),
        "max": float(np.max(combined)),
        "mean": float(np.mean(combined)),
        "std": float(np.std(combined)),
        "threshold": 1.0,
        "channels": channels,
        "channelThresholds": thresholds,
        "channelScores": raw,
    }


def load_bundle(bundle: dict) -> dict:
    """HOKO ckpt 묶음을 추론용으로 올린다(정상 분포·스케일은 state_dict 버퍼에 들어 있다)."""
    if bundle.get("hokoVersion") != HOKO_VERSION:
        raise ValueError("예전 방식으로 학습된 HOKO 모델입니다. HOKO 모델을 다시 학습해 주세요.")
    channels = [str(c) for c in bundle["channels"]]
    nets = {}
    for ch in channels:
        net = HokoAnomaly()
        net.load_state_dict(bundle["state_dicts"][ch], strict=True)
        net.eval()
        nets[ch] = (net, float(bundle["thresholds"][ch]))
    return {"arch": BUNDLE_ARCH, "modelArch": bundle.get("modelArch"), "channels": channels,
            "length": int(bundle.get("length") or 0), "nets": nets}


def infer(model: dict, sensor_data) -> tuple[float, dict]:
    """채널별 점수/임계치 배율의 최댓값을 점수로, 채널별 값을 detail로 돌려준다."""
    channels = model["channels"]
    if not isinstance(sensor_data, list) or len(sensor_data) != len(channels):
        raise ValueError(f"이 HOKO 모델은 채널 {channels} 순서의 입력 {len(channels)}개가 필요합니다")
    detail, best = {}, 0.0
    with torch.no_grad():
        for ch, row in zip(channels, sensor_data):
            arr = np.asarray(row, dtype=np.float32)
            if arr.ndim != 1 or not (MIN_LEN <= arr.size <= MAX_LEN) or not np.isfinite(arr).all():
                raise ValueError("HOKO 입력에 유효하지 않은 값(길이·NaN/Inf)이 있습니다")
            sig = prepare_signal(arr)
            if model["length"] and sig.size != model["length"]:
                raise ValueError(f"HOKO 입력 길이가 학습({model['length']})과 다릅니다 (현재 {sig.size})")
            net, thr = model["nets"][ch]
            score = float(net.score(net.envelopes(torch.from_numpy(sig[None, :]))).item())
            ratio = score / thr
            if not np.isfinite(ratio):
                raise ValueError("점수가 유효하지 않은 값(NaN/Inf)입니다")
            detail[ch] = {"score": score, "threshold": thr, "ratio": ratio}
            best = max(best, ratio)
    return best, {"channels": detail}
