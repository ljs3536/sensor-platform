"""모델 파일 저장소 추상화 및 로컬/PVC 파일시스템 구현.

역할 및 책임:
- `/data/models` 볼륨을 `sensor-compute-ai` 단독 소유 모델 저장소로 관리하며,
  향후 K8s 전환 시 NFS PVC 또는 MinIO/S3로 교체 가능한 `ModelStorage` 추상 인터페이스를 제공한다.
- `file_key` 경로 역참조(`..`, 숨김 파일 등)를 정규식으로 차단한다.
- 기본 모델(`default.ckpt`, `default_prototype.npy`)은 삭제를 금지하고 기동 시 시드 폴더에서 원자적으로 복사한다.
- 기동 시 DB `ai_model`에 없는 고아 모델 파일(`.ckpt`, `_prototype.npy`) 및 잔여 `.tmp` 파일을 일괄 정리한다.

주요 연동 대상:
- 로컬/PVC 파일시스템(`/data/models`, `default_model/`), `app.ai.ai_service`, `app.main`.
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
    """모델 `file_key`의 안전성(경로 탐색 방지, 허용 문자·길이 1~64)을 검증한다."""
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
        """모델 저장 디렉터리와 기본 모델 시드 디렉터리를 설정하고 저장 폴더를 생성한다."""
        self._dir = Path(model_dir)
        self._dir.mkdir(parents=True, exist_ok=True)
        self._seed_dir = Path(seed_dir) if seed_dir is not None else None

    def local_dir(self) -> Path:
        """PyTorch 워커가 모델 파일을 읽고 쓰는 로컬 디렉터리 경로를 보장 후 반환한다."""
        self._dir.mkdir(parents=True, exist_ok=True)
        return self._dir

    def model_paths(self, file_key: str) -> tuple[Path, Path]:
        """검증된 `file_key`에 대응하는 `(ckpt_path, proto_path)` 경로 쌍을 반환한다."""
        key = validate_file_key(file_key)
        return self._dir / f"{key}.ckpt", self._dir / f"{key}_prototype.npy"

    def file_status(self, file_key: str) -> dict[str, bool]:
        """모델 체크포인트와 프로토타입 파일의 존재 및 0바이트 초과 여부를 점검한다."""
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
        """기본 모델 시드 파일이 저장소에 없으면 임시 파일 복사 + `os.replace`로 원자적 배치한다."""
        if self._seed_dir is None or not self._seed_dir.exists():
            return
        self._dir.mkdir(parents=True, exist_ok=True)
        for filename in (f"{DEFAULT_MODEL_KEY}.ckpt", f"{DEFAULT_MODEL_KEY}_prototype.npy"):
            src = self._seed_dir / filename
            dst = self._dir / filename
            if not src.is_file():
                continue
            # 이미 정상 크기 파일이 존재하면 덮어쓰지 않고 보존한다.
            if dst.is_file() and dst.stat().st_size > 0:
                continue
            try:
                # 같은 디렉터리에 임시 파일을 만든 뒤 os.replace로 원자적 교체해 부분 쓰기를 방지한다.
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
        """지정 모델의 `.ckpt`, `_prototype.npy` 및 관련 `.tmp` 파일을 삭제한다(`default` 삭제 금지)."""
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
        """DB에 없는 고아 모델 파일과 중단된 쓰기 잔여 `.tmp` 파일을 찾아 삭제한다."""
        if not self._dir.exists():
            return []
        keep = {str(k).strip() for k in valid_file_keys if str(k or "").strip()}
        # default 모델은 DB 목록과 무관하게 항상 보존 대상에 포함한다.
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
            # 파일명 접미사에서 file_key를 역추출해 유효 목록(keep)에 없으면 삭제한다.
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
