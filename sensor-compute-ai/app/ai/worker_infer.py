"""초음파 AI 추론 서브프로세스 워커 (--stdin JSONL 입출력, 파일 mtime 기반 LRU 캐시)."""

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

from app.ai.model_io import load_checkpoint, load_prototype, resolve_model_pair
from app.ai.model_ultrasonic_cnn import Classifier

_SAFE_LOCATION = re.compile(r"^[A-Za-z0-9_.\-]{1,64}$")
EXPECTED_BINS = 320
MAX_MODEL_CACHE = 32


def normalize_state_dict(state_dict: dict) -> dict:
    return {
        (k[len("model.") :] if k.startswith("model.") else k): v
        for k, v in state_dict.items()
    }


def load_cached_model(cache: OrderedDict, ckpt_path: str, proto_path: str):
    key = (ckpt_path, proto_path)
    stamp = (os.stat(ckpt_path).st_mtime_ns, os.stat(proto_path).st_mtime_ns)
    hit = cache.get(key)
    if hit is not None and hit[0] == stamp:
        cache.move_to_end(key)
        return hit[1], hit[2]

    bundle = load_checkpoint(ckpt_path)
    state_dict = bundle["state_dict"] if isinstance(bundle, dict) and "state_dict" in bundle else bundle
    n_filters = int(bundle.get("n_filters", 20)) if isinstance(bundle, dict) else 20

    model = Classifier(n_filters=n_filters)
    model.load_state_dict(normalize_state_dict(state_dict), strict=False)
    model.eval()

    prototype = load_prototype(proto_path, bundle).astype(np.float32)
    proto = torch.from_numpy(prototype).float()
    if proto.ndim == 2:
        proto = proto.squeeze(0)

    cache[key] = (stamp, model, proto)
    cache.move_to_end(key)
    while len(cache) > MAX_MODEL_CACHE:
        cache.popitem(last=False)
    return model, proto


def parse_signal_text(text: str) -> np.ndarray:
    parts = [p.strip() for p in str(text).split("|") if p.strip() != ""]
    arr = np.asarray([float(p) for p in parts], dtype=np.float32)
    if arr.size == 0 or not np.isfinite(arr).all():
        raise ValueError("추론 데이터에 비어 있거나 유효하지 않은 값(NaN/Inf)이 있습니다")
    if arr.size != EXPECTED_BINS:
        raise ValueError(f"추론 데이터 길이는 {EXPECTED_BINS}개여야 합니다 (현재 {arr.size}개)")
    return arr


def main() -> None:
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

            target_ckpt, target_npy = resolve_model_pair(ckpt_path, proto_path, default_ckpt_path, default_proto_path)
            model, proto = load_cached_model(model_cache, target_ckpt, target_npy)
            signal = parse_signal_text(sensor_data)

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
