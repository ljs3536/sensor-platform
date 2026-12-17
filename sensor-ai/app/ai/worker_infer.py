"""초음파·진동 AI 추론 서브프로세스 워커 (`--stdin` JSONL 프로토콜, 파일 `mtime_ns` 기반 LRU 모델 캐시).

역할 및 책임:
- 모델 파일(ckpt 묶음)의 `arch`로 추론 방식을 고른다: 초음파 ProtoNet(기존 단일 ckpt) · 진동 ProtoNet(`vib_protonet`)
  · HOKO(`hoko`, 초음파·진동 공용 `engine_hoko`). 채널 묶음 모델에 파이프 문자열(초음파 320점)이 오면 1채널 입력으로 감싼다.
- `WorkerPool`이 스폰한 독립 파이썬 서브프로세스로 상주하며, 표준입력(`stdin`)으로 한 줄씩 JSON 요청
  (`{location, sensorData, url}`)을 받아 초음파 320빈 스펙트럼의 이상 점수(프로토타입과의 L2 거리)를 계산한다.
- 최대 `MAX_MODEL_CACHE`(32)개 모델을 파일 수정 시각(`st_mtime_ns`)과 함께 LRU 캐싱하여
  반복 추론 지연을 줄이면서도 재학습으로 파일이 교체되면 즉시 자동 리로드한다.
- CPU 스레드 경합 방지를 위해 `OMP_NUM_THREADS`(기본 2)로 PyTorch 스레드 수를 제한한다.

주요 연동 대상:
- `app.ai.worker_pool.WorkerPool`, `app.ai.model_io`, `app.ai.model_ultrasonic_cnn.Classifier`,
  로컬/PVC 모델 저장소(`/data/models`), PyTorch, NumPy.
"""

from __future__ import annotations

import argparse
import json
import os
import re
import sys
from collections import OrderedDict

import numpy as np
import torch

_TORCH_THREADS = int(os.environ.get("OMP_NUM_THREADS", "2") or 2)
if _TORCH_THREADS > 0:
    torch.set_num_threads(_TORCH_THREADS)

from app.ai import engine_hoko
from app.ai.model_io import load_checkpoint, load_prototype, resolve_model_pair
from app.ai.model_ultrasonic_cnn import Classifier
from app.ai.model_vibe_cnn import Classifier as VibClassifier

_SAFE_LOCATION = re.compile(r"^[A-Za-z0-9_.\-]{1,64}$")
EXPECTED_BINS = 320
ARCH_VIB = "vib_protonet"
MAX_MODEL_CACHE = 32


def normalize_state_dict(state_dict: dict) -> dict:
    """PyTorch Lightning 체크포인트 키 접두어(`model.`)를 제거해 `Classifier` state_dict와 맞춘다."""
    return {
        (k[len("model.") :] if k.startswith("model.") else k): v
        for k, v in state_dict.items()
    }


def load_cached_model(cache: OrderedDict, ckpt_path: str, proto_path: str):
    """`(ckpt_path, proto_path)` 모델을 파일 `mtime_ns` 검증 기반 LRU 캐시에서 조회하거나 새로 로드한다.

    Args:
        cache: `{(ckpt_path, proto_path): (stamp, model, proto)}` 형태의 `OrderedDict`.
        ckpt_path: 체크포인트(`.ckpt`) 절대 경로.
        proto_path: 프로토타입(`_prototype.npy`) 절대 경로.

    Returns:
        `(eval 모드의 Classifier 모델, 1D float32 prototype 텐서)` 튜플.
    """
    key = (ckpt_path, proto_path)
    # 체크포인트·프로토타입 두 파일의 나노초 수정 시각을 비교해 파일 교체 시 캐시를 무효화한다.
    stamp = (os.stat(ckpt_path).st_mtime_ns, os.stat(proto_path).st_mtime_ns)
    hit = cache.get(key)
    if hit is not None and hit[0] == stamp:
        cache.move_to_end(key)
        return hit[1], hit[2]

    bundle = load_checkpoint(ckpt_path)
    if isinstance(bundle, dict) and bundle.get("arch") in (ARCH_VIB, engine_hoko.BUNDLE_ARCH):
        model = _load_vib_bundle(bundle, proto_path) if bundle["arch"] == ARCH_VIB else engine_hoko.load_bundle(bundle)
        cache[key] = (stamp, model, None)
        cache.move_to_end(key)
        while len(cache) > MAX_MODEL_CACHE:
            cache.popitem(last=False)
        return model, None

    state_dict = bundle["state_dict"] if isinstance(bundle, dict) and "state_dict" in bundle else bundle
    n_filters = int(bundle.get("n_filters", 20)) if isinstance(bundle, dict) else 20

    model = Classifier(n_filters=n_filters)
    model.load_state_dict(normalize_state_dict(state_dict), strict=False)
    model.eval()

    prototype = load_prototype(proto_path, bundle).astype(np.float32)
    proto = torch.from_numpy(prototype).float()
    if proto.ndim == 2:
        proto = proto.squeeze(0)

    # 캐시 용량(MAX_MODEL_CACHE=32)을 초과하면 가장 오래 사용하지 않은 모델부터 퇴출한다.
    cache[key] = (stamp, model, proto)
    cache.move_to_end(key)
    while len(cache) > MAX_MODEL_CACHE:
        cache.popitem(last=False)
    return model, proto


def _load_vib_bundle(bundle: dict, proto_path: str) -> dict:
    """진동 ProtoNet 묶음(채널별 state_dict·임계치 + `[C, D]` prototype)을 추론용으로 올린다."""
    channels = [str(c) for c in bundle["channels"]]
    n_filters = int(bundle.get("n_filters", 20))
    protos = np.load(proto_path, allow_pickle=False).astype(np.float32)
    if protos.ndim != 2 or protos.shape[0] != len(channels):
        raise ValueError("진동 모델 prototype 모양이 채널 수와 맞지 않습니다")
    nets = {}
    for idx, ch in enumerate(channels):
        net = VibClassifier(n_filters=n_filters)
        net.load_state_dict(normalize_state_dict(bundle["state_dicts"][ch]), strict=True)
        net.eval()
        nets[ch] = (net, torch.from_numpy(protos[idx]).float(), float(bundle["thresholds"][ch]))
    return {"arch": ARCH_VIB, "channels": channels, "length": int(bundle.get("length") or 0), "nets": nets}


def infer_bundle(model: dict, sensor_data) -> tuple[float, dict]:
    """채널 묶음 모델(진동 ProtoNet · HOKO) 추론."""
    if model["arch"] == engine_hoko.BUNDLE_ARCH:
        return engine_hoko.infer(model, sensor_data)
    return infer_vib(model, sensor_data)


def infer_vib(model: dict, sensor_data) -> tuple[float, dict]:
    """채널별 거리/임계치 배율을 구해 최댓값을 점수로, 채널별 값을 detail로 돌려준다."""
    channels = model["channels"]
    if not isinstance(sensor_data, list) or len(sensor_data) != len(channels):
        raise ValueError(f"이 모델은 채널 {channels} 순서의 특징 {len(channels)}개가 필요합니다")
    detail = {}
    best = 0.0
    with torch.no_grad():
        for ch, row in zip(channels, sensor_data):
            arr = np.asarray(row, dtype=np.float32)
            if arr.ndim != 1 or not np.isfinite(arr).all():
                raise ValueError("진동 특징에 유효하지 않은 값(NaN/Inf)이 있습니다")
            if model["length"] and arr.size != model["length"]:
                raise ValueError(f"진동 특징 길이가 학습({model['length']})과 다릅니다 (현재 {arr.size})")
            net, proto, thr = model["nets"][ch]
            emb = net(torch.from_numpy(arr[None, :])).squeeze(0)
            dist = float(torch.norm(emb - proto).item())
            ratio = dist / thr
            if not np.isfinite(ratio):
                raise ValueError("점수가 유효하지 않은 값(NaN/Inf)입니다")
            detail[ch] = {"score": dist, "threshold": thr, "ratio": ratio}
            best = max(best, ratio)
    return best, {"channels": detail}


def parse_signal_text(text: str) -> np.ndarray:
    """파이프(`|`)로 구분된 320개 초음파 스펙트럼 문자열을 `float32[320]` 배열로 파싱·검증한다."""
    parts = [p.strip() for p in str(text).split("|") if p.strip() != ""]
    arr = np.asarray([float(p) for p in parts], dtype=np.float32)
    if arr.size == 0 or not np.isfinite(arr).all():
        raise ValueError("추론 데이터에 비어 있거나 유효하지 않은 값(NaN/Inf)이 있습니다")
    if arr.size != EXPECTED_BINS:
        raise ValueError(f"추론 데이터 길이는 {EXPECTED_BINS}개여야 합니다 (현재 {arr.size}개)")
    return arr


def main() -> None:
    """`--stdin` JSONL 루프를 돌며 초음파 임베딩 L2 거리(이상 점수)를 계산해 `stdout`으로 출력한다."""
    parser = argparse.ArgumentParser()
    parser.add_argument("--stdin", action="store_true")
    args = parser.parse_args()
    if not args.stdin:
        raise ValueError("This script requires --stdin JSON input.")

    model_cache: OrderedDict = OrderedDict()

    while True:
        line = sys.stdin.readline()
        if not line:
            break
        try:
            payload = json.loads(line)
            location = str(payload["location"] or "").strip()
            if not _SAFE_LOCATION.match(location) or ".." in location or location.startswith("."):
                raise ValueError("유효하지 않은 location 형식입니다")
            sensor_data = payload["sensorData"]
            url = payload["url"]

            ckpt_path = os.path.join(url, f"{location}.ckpt")
            default_ckpt_path = os.path.join(url, "default.ckpt")
            proto_path = os.path.join(url, f"{location}_prototype.npy")
            default_proto_path = os.path.join(url, "default_prototype.npy")

            if payload.get("arch") == ARCH_VIB or not isinstance(sensor_data, str):
                # 채널 묶음 입력: 진동 ProtoNet·HOKO. 기본 모델이 없으므로 대체하지 않는다(파일이 없으면 오류).
                model, _ = load_cached_model(model_cache, ckpt_path, proto_path)
                if not isinstance(model, dict):
                    raise ValueError("채널별 입력을 초음파 ProtoNet 모델로 추론할 수 없습니다")
                score, detail = infer_bundle(model, sensor_data)
                print(json.dumps({"ok": True, "location": location, "arch": model["arch"], "score": score, "detail": detail},
                                 ensure_ascii=False), flush=True)
                continue

            target_ckpt, target_npy = resolve_model_pair(ckpt_path, proto_path, default_ckpt_path, default_proto_path)
            model, proto = load_cached_model(model_cache, target_ckpt, target_npy)
            if isinstance(model, dict):
                # 초음파 HOKO 모델(1채널)에 기존 초음파 320점 입력이 온 경우
                if len(model["channels"]) != 1:
                    raise ValueError("이 모델은 채널별 입력이 필요합니다")
                score, detail = infer_bundle(model, [parse_signal_text(sensor_data).tolist()])
                print(json.dumps({"ok": True, "location": location, "arch": model["arch"], "score": score, "detail": detail},
                                 ensure_ascii=False), flush=True)
                continue
            signal = parse_signal_text(sensor_data)

            # 추론 이상 점수 = 1D CNN 임베딩 벡터와 정상 클래스 프로토타입 간의 유클리드(L2) 거리
            with torch.no_grad():
                x = torch.from_numpy(signal[None, :]).float()
                emb = model(x).squeeze(0)
                score = float(torch.norm(emb - proto).item())

            if not np.isfinite(score):
                raise ValueError("점수가 유효하지 않은 값(NaN/Inf)입니다")

            print(
                json.dumps(
                    {"ok": True, "location": location, "prototypeReady": True, "score": score},
                    ensure_ascii=False,
                ),
                flush=True,
            )
        except Exception as exc:
            print(json.dumps({"ok": False, "error": str(exc)}, ensure_ascii=False), flush=True)


if __name__ == "__main__":
    main()
