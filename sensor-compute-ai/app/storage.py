"""모델 파일 저장소 추상화 (K8s 전환 시 NFS PVC 또는 MinIO/S3 교체 대비).

아키텍처 2.2 · 5장 · 보완사항 2.8:
- /data/models 볼륨은 sensor-compute-ai만 단독 소유한다.
- 기본 모델(default.ckpt, default_prototype.npy)은 절대 삭제하지 않으며,
  기동 시 seed 폴더에서 원자적으로 복사한다.
- 기동 시 DB ai_model에 없는 고아 모델 파일(.ckpt, _prototype.npy, .tmp)을 정리한다.
"""

from __future__ import annotations

import logging
import os
import re
import shutil
import tempfile
from abc import ABC, abstractmethod
from pathlib import Path
from typing import Iterable

logger = logging.getLogger("sensor_compute_ai.storage")

DEFAULT_MODEL_KEY = "default"
_SAFE_FILE_KEY = re.compile(r"^[A-Za-z0-9_.\-]{1,64}$")


def validate_file_key(file_key: str) -> str:
    key = str(file_key or "").strip()
    if not _SAFE_FILE_KEY.match(key) or ".." in key or key.startswith("."):
        raise ValueError(f"유효하지 않은 file_key 형식입니다: {file_key!r}")
    return key


class ModelStorage(ABC):
    """모델 파일 저장소 인터페이스 (로컬 Bind Mount / NFS / MinIO 확장용)."""

    @abstractmethod
    def local_dir(self) -> Path:
        """PyTorch 워커가 읽고 쓰는 로컬(또는 캐시) 모델 폴더."""

    @abstractmethod
    def model_paths(self, file_key: str) -> tuple[Path, Path]:
        """(ckpt_path, proto_path) 쌍을 반환한다."""

    @abstractmethod
    def file_status(self, file_key: str) -> dict[str, bool]:
        """{file_ok, ckpt_ok, proto_ok} 상태를 반환한다."""

    @abstractmethod
    def seed_default_model(self) -> None:
        """기본 모델 시드 파일이 있으면 원자적으로 복사한다(기존 파일은 덮어쓰지 않음)."""

    @abstractmethod
    def delete_model_files(self, file_key: str) -> list[str]:
        """모델 파일(.ckpt, _prototype.npy, .tmp)을 삭제하고 삭제된 파일명 목록을 반환한다."""

    @abstractmethod
    def cleanup_orphans(self, valid_file_keys: Iterable[str]) -> list[str]:
        """DB에 존재하지 않는 고아 모델 파일 및 잔여 .tmp 파일을 정리한다."""


class LocalModelStorage(ModelStorage):
    """로컬/PVC 파일시스템 기반 ModelStorage 구현."""

    def __init__(self, model_dir: Path, seed_dir: Path | None = None) -> None:
        self._dir = Path(model_dir)
        self._dir.mkdir(parents=True, exist_ok=True)
        self._seed_dir = Path(seed_dir) if seed_dir is not None else None

    def local_dir(self) -> Path:
        self._dir.mkdir(parents=True, exist_ok=True)
        return self._dir

    def model_paths(self, file_key: str) -> tuple[Path, Path]:
        key = validate_file_key(file_key)
        return self._dir / f"{key}.ckpt", self._dir / f"{key}_prototype.npy"

    def file_status(self, file_key: str) -> dict[str, bool]:
        if not file_key:
            return {"file_ok": False, "ckpt_ok": False, "proto_ok": False}
        try:
            ckpt, proto = self.model_paths(file_key)
        except ValueError:
            return {"file_ok": False, "ckpt_ok": False, "proto_ok": False}
        ckpt_ok = ckpt.is_file() and ckpt.stat().st_size > 0
        proto_ok = proto.is_file() and proto.stat().st_size > 0
        return {"file_ok": ckpt_ok and proto_ok, "ckpt_ok": ckpt_ok, "proto_ok": proto_ok}

    def seed_default_model(self) -> None:
        if self._seed_dir is None or not self._seed_dir.exists():
            return
        self._dir.mkdir(parents=True, exist_ok=True)
        for filename in (f"{DEFAULT_MODEL_KEY}.ckpt", f"{DEFAULT_MODEL_KEY}_prototype.npy"):
            src = self._seed_dir / filename
            dst = self._dir / filename
            if not src.is_file():
                continue
            if dst.is_file() and dst.stat().st_size > 0:
                continue
            try:
                fd, tmp_name = tempfile.mkstemp(prefix=f".{filename}.", suffix=".tmp", dir=str(self._dir))
                os.close(fd)
                try:
                    shutil.copy2(src, tmp_name)
                    try:
                        os.chmod(tmp_name, 0o644)
                    except OSError:
                        pass
                    os.replace(tmp_name, dst)
                    logger.info("Seeded default model file: %s", dst)
                except Exception:
                    try:
                        os.unlink(tmp_name)
                    except OSError:
                        pass
                    raise
            except OSError as exc:
                logger.warning("Failed to seed default model file %s: %s", filename, exc)

    def delete_model_files(self, file_key: str) -> list[str]:
        key = validate_file_key(file_key)
        if key == DEFAULT_MODEL_KEY:
            raise ValueError("기본 모델(default) 파일은 삭제할 수 없습니다")
        ckpt, proto = self.model_paths(key)
        targets = [ckpt, proto]
        if self._dir.exists():
            targets.extend(self._dir.glob(f".{ckpt.name}.*.tmp"))
            targets.extend(self._dir.glob(f".{proto.name}.*.tmp"))
        removed: list[str] = []
        for path in targets:
            try:
                if path.exists():
                    path.unlink()
                    removed.append(path.name)
            except OSError as exc:
                logger.warning("Failed to delete model file %s: %s", path, exc)
        return removed

    def cleanup_orphans(self, valid_file_keys: Iterable[str]) -> list[str]:
        if not self._dir.exists():
            return []
        keep = {str(k).strip() for k in valid_file_keys if str(k or "").strip()}
        keep.add(DEFAULT_MODEL_KEY)
        removed: list[str] = []
        for path in list(self._dir.iterdir()):
            if not path.is_file():
                continue
            name = path.name
            if name.endswith(".tmp"):
                try:
                    path.unlink()
                    removed.append(name)
                except OSError as exc:
                    logger.warning("Failed to clean temp file %s: %s", name, exc)
                continue
            key: str | None = None
            if name.endswith("_prototype.npy"):
                key = name[: -len("_prototype.npy")]
            elif name.endswith(".ckpt"):
                key = name[: -len(".ckpt")]
            if key is not None and key not in keep:
                try:
                    path.unlink()
                    removed.append(name)
                except OSError as exc:
                    logger.warning("Failed to clean orphan model file %s: %s", name, exc)
        if removed:
            logger.info("Cleaned %d orphan/temp model files: %s", len(removed), removed)
        return removed
