"""모델 파일(.ckpt, _prototype.npy) 원자적 저장·로드 (ai_server_ultrasonic/model_io.py 이식)."""

from __future__ import annotations

import os
import tempfile
import time

import numpy as np
import torch

_REPLACE_RETRY = 10
_REPLACE_WAIT_SEC = 0.1
_LOAD_RETRY = 2
_LOAD_WAIT_SEC = 0.3


def _remove_quietly(path: str) -> None:
    try:
        os.remove(path)
    except OSError:
        pass


def _write_temp(target_path: str, writer) -> str:
    directory = os.path.dirname(os.path.abspath(target_path))
    os.makedirs(directory, exist_ok=True)
    fd, tmp_path = tempfile.mkstemp(
        dir=directory, prefix="." + os.path.basename(target_path) + ".", suffix=".tmp"
    )
    try:
        with os.fdopen(fd, "wb") as f:
            writer(f)
            f.flush()
            os.fsync(f.fileno())
        try:
            os.chmod(tmp_path, 0o644)
        except OSError:
            pass
    except BaseException:
        _remove_quietly(tmp_path)
        raise
    return tmp_path


def _replace(tmp_path: str, target_path: str) -> None:
    for attempt in range(_REPLACE_RETRY):
        try:
            os.replace(tmp_path, target_path)
            return
        except PermissionError:
            if attempt == _REPLACE_RETRY - 1:
                _remove_quietly(tmp_path)
                raise
            time.sleep(_REPLACE_WAIT_SEC)


def save_model_pair(ckpt_obj, ckpt_path: str, proto_arr, proto_path: str) -> None:
    """임시 파일 작성+fsync 후 prototype -> ckpt 순으로 원자적 교체(ckpt 내부에도 prototype 포함)."""
    proto_arr = np.asarray(proto_arr, dtype=np.float32)
    if isinstance(ckpt_obj, dict):
        ckpt_obj = dict(ckpt_obj)
        ckpt_obj["prototype"] = torch.from_numpy(proto_arr.copy())
    tmp_ckpt = _write_temp(ckpt_path, lambda f: torch.save(ckpt_obj, f))
    try:
        tmp_proto = _write_temp(proto_path, lambda f: np.save(f, proto_arr))
    except BaseException:
        _remove_quietly(tmp_ckpt)
        raise
    try:
        _replace(tmp_proto, proto_path)
    except BaseException:
        _remove_quietly(tmp_ckpt)
        raise
    _replace(tmp_ckpt, ckpt_path)


def resolve_model_pair(ckpt_path: str, proto_path: str, default_ckpt_path: str, default_proto_path: str) -> tuple[str, str]:
    if os.path.exists(ckpt_path) and os.path.exists(proto_path):
        return ckpt_path, proto_path
    if os.path.exists(default_ckpt_path) and os.path.exists(default_proto_path):
        return default_ckpt_path, default_proto_path
    if os.path.exists(ckpt_path) or os.path.exists(proto_path):
        raise FileNotFoundError(
            f"모델 파일 짝이 맞지 않습니다(ckpt={os.path.exists(ckpt_path)}, prototype={os.path.exists(proto_path)}): {ckpt_path}"
        )
    raise FileNotFoundError(f"Checkpoint not found: {ckpt_path}")


def _load_with_retry(loader, path: str):
    last_exc = None
    for attempt in range(_LOAD_RETRY):
        try:
            return loader(path)
        except FileNotFoundError:
            raise
        except Exception as exc:
            last_exc = exc
            if attempt < _LOAD_RETRY - 1:
                time.sleep(_LOAD_WAIT_SEC)
    raise RuntimeError(f"모델 파일을 읽지 못했습니다({os.path.basename(path)}): {last_exc}")


def load_checkpoint(ckpt_path: str):
    return _load_with_retry(lambda p: torch.load(p, map_location="cpu", weights_only=False), ckpt_path)


def load_prototype(proto_path: str, bundle=None):
    if isinstance(bundle, dict) and isinstance(bundle.get("prototype"), torch.Tensor):
        return bundle["prototype"].detach().cpu().numpy()
    return _load_with_retry(np.load, proto_path)
