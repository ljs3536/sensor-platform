"""초음파 AI 모델 파일 쌍(`.ckpt`, `_prototype.npy`) 원자적 저장·해석·재시도 로드 모듈.

역할 및 책임:
- 학습 완료 시 동일 디렉터리에 `.tmp` 임시 파일을 작성하고 `fsync` 후
  `_prototype.npy` -> `.ckpt` 순으로 `os.replace` 교체하여 추론 워커의 반쪽 파일 읽기를 방지한다.
- `.ckpt` 딕셔너리 내부에도 `prototype` 텐서를 동봉해 단일 파일 로드 일관성을 높인다.
- Windows/NFS 파일 잠금 충돌을 대비한 교체 재시도(`_REPLACE_RETRY`) 및 로드 재시도(`_LOAD_RETRY`)를 제공한다.

주요 연동 대상:
- `app.ai.worker_train.main`, `app.ai.worker_infer.main`, 로컬/PVC 파일시스템, PyTorch(`torch.save`/`load`), NumPy.
"""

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
    """임시 파일 삭제 시 파일 부재/권한 오류를 무시하고 조용히 정리한다."""
    try:
        os.remove(path)
    except OSError:
        pass


def _write_temp(target_path: str, writer) -> str:
    """대상 파일과 같은 디렉터리에 숨김 `.tmp` 파일을 생성해 데이터를 쓰고 `fsync` 후 경로를 반환한다."""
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
    """임시 파일을 대상 경로로 원자적 교체(`os.replace`)하며 `PermissionError` 시 최대 10회 재시도한다."""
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
    """임시 파일 작성+`fsync` 후 `prototype` -> `ckpt` 순으로 원자적 교체(`ckpt` 내부에도 `prototype` 동봉)."""
    proto_arr = np.asarray(proto_arr, dtype=np.float32)
    # ckpt 번들 내부에도 prototype 텐서를 함께 넣어 추론 시 버전 불일치 위험을 차단한다.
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
    """요청 모델 쌍이 모두 존재하면 반환하고, 둘 다 없을 때만 기본 모델(`default`) 쌍으로 폴백한다.

    한쪽 파일만 존재하는 깨진 상태에서는 `FileNotFoundError`를 발생시켜 불일치 추론을 막는다.
    """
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
    """동시 교체 직후 일시적 읽기 오류에 대비해 로더를 최대 `_LOAD_RETRY`회 재시도한다."""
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
    """CPU 매핑(`map_location="cpu"`)으로 PyTorch 체크포인트(`.ckpt`)를 재시도 안전하게 로드한다."""
    return _load_with_retry(lambda p: torch.load(p, map_location="cpu", weights_only=False), ckpt_path)


def load_prototype(proto_path: str, bundle=None):
    """프로토타입 임베딩 벡터를 로드한다(`bundle` 내장 텐서 우선, 없으면 `.npy` 파일 로드)."""
    if isinstance(bundle, dict) and isinstance(bundle.get("prototype"), torch.Tensor):
        return bundle["prototype"].detach().cpu().numpy()
    return _load_with_retry(np.load, proto_path)
