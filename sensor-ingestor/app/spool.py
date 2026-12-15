"""MariaDB 장애 시 패킷·설정을 디스크(/data/spool/*.jsonl)에 안전하게 적재하고 복구 후 재적재하는 스풀 저장소."""

from __future__ import annotations

import json
import os
import threading
import time
from datetime import datetime
from pathlib import Path
from typing import Any, Iterator

from app.config import KST


class SpoolStore:
    """크래시 안전 JSONL 스풀.

    - 쓰기 시 개별 레코드를 append + flush + os.fsync 하여 SIGKILL 직전까지 받은 패킷을 보존한다.
    - 파일 크기(또는 레코드 수) 한도에 도달하면 다음 파일로 회전한다.
    - 재적재 시 가장 오래된 파일부터 순서대로 읽으며, 파일 내 모든 행이 DB에 커밋된 뒤에만 삭제한다.
      현재 기록 중인 파일도 DB 복구 시 새 파일로 회전(freeze)한 뒤 안전하게 재적재한다.
    - 회전 이후 다른 스레드가 새로 만든 활성 파일은 재적재 목록에서 제외한다
      (읽은 뒤 삭제하기 전에 추가된 줄이 함께 지워지는 경합 방지).
    - DB가 거부한 데이터 오류 레코드는 재적재 대상이 아닌 quarantine/ 하위에 따로 보존한다(삭제하지 않음).
    """

    def __init__(self, spool_dir: Path, max_records_per_file: int = 500) -> None:
        self.spool_dir = Path(spool_dir)
        self.spool_dir.mkdir(parents=True, exist_ok=True)
        self.max_records_per_file = max(1, int(max_records_per_file))
        self._lock = threading.Lock()
        self._seq = 0
        self._active_path: Path | None = None
        self._active_count = 0
        self.quarantine_dir = self.spool_dir / "quarantine"
        self._quarantined = 0

    def _new_file_path(self) -> Path:
        self._seq += 1
        stamp = datetime.now(KST).strftime("%Y%m%d_%H%M%S_%f")
        return self.spool_dir / f"spool_{stamp}_{os.getpid()}_{self._seq:06d}.jsonl"

    def append(self, op: str, data: dict[str, Any]) -> Path:
        """스풀에 레코드 1건을 기록하고 fsync까지 완료한다."""
        record = {
            "op": op,
            "spooled_at": time.time(),
            "data": data,
        }
        line = json.dumps(record, ensure_ascii=False, separators=(",", ":")) + "\n"
        with self._lock:
            self.spool_dir.mkdir(parents=True, exist_ok=True)
            if self._active_path is None or self._active_count >= self.max_records_per_file:
                self._active_path = self._new_file_path()
                self._active_count = 0
            path = self._active_path
            with open(path, "a", encoding="utf-8") as fp:
                fp.write(line)
                fp.flush()
                os.fsync(fp.fileno())
            self._active_count += 1
            return path

    def rotate(self) -> None:
        """현재 활성 스풀 파일을 닫아 재적재 대상으로 확정한다."""
        with self._lock:
            self._active_path = None
            self._active_count = 0

    def list_pending_files(self, include_active: bool = True) -> list[Path]:
        """재적재 대기 중인 스풀 파일 목록을 시간순(파일명 오름차순)으로 반환한다.

        include_active=False 이면 현재 append 중인 활성 파일을 제외한다(재적재 경합 방지).
        """
        with self._lock:
            if not self.spool_dir.exists():
                return []
            active = self._active_path
            return sorted(
                (
                    p
                    for p in self.spool_dir.iterdir()
                    if p.is_file()
                    and p.name.endswith(".jsonl")
                    and p.stat().st_size > 0
                    and (include_active or p != active)
                ),
                key=lambda p: p.name,
            )

    def pending_count(self) -> int:
        return len(self.list_pending_files())

    def iter_records(self, path: Path) -> Iterator[tuple[int, dict[str, Any]]]:
        """스풀 파일의 JSONL 레코드를 순회한다. 깨진 꼬리 줄(SIGKILL 중반 쓰기 등)은 건너뛴다."""
        with open(path, "r", encoding="utf-8") as fp:
            for lineno, raw in enumerate(fp, 1):
                line = raw.strip()
                if not line:
                    continue
                try:
                    obj = json.loads(line)
                except json.JSONDecodeError:
                    continue
                if isinstance(obj, dict) and "op" in obj and isinstance(obj.get("data"), dict):
                    yield lineno, obj

    def quarantine(self, op: str, data: dict[str, Any], error: str) -> Path:
        """DB가 데이터 오류로 거부한 레코드를 quarantine/*.jsonl 에 fsync 보존한다(재적재·삭제 대상 아님)."""
        record = {
            "op": op,
            "error": str(error),
            "quarantined_at": datetime.now(KST).isoformat(timespec="milliseconds"),
            "data": data,
        }
        line = json.dumps(record, ensure_ascii=False, separators=(",", ":"), default=str) + "\n"
        with self._lock:
            self.quarantine_dir.mkdir(parents=True, exist_ok=True)
            path = self.quarantine_dir / f"quarantine_{datetime.now(KST).strftime('%Y%m%d')}.jsonl"
            with open(path, "a", encoding="utf-8") as fp:
                fp.write(line)
                fp.flush()
                os.fsync(fp.fileno())
            self._quarantined += 1
            return path

    def quarantined_count(self) -> int:
        """이번 기동 이후 격리된 레코드 수."""
        with self._lock:
            return self._quarantined

    def remove(self, path: Path) -> None:
        """재적재 완료된 스풀 파일을 삭제한다."""
        with self._lock:
            if self._active_path == path:
                self._active_path = None
                self._active_count = 0
            try:
                path.unlink(missing_ok=True)
            except OSError:
                pass
