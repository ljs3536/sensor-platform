"""크래시 안전 디스크 JSONL 스풀(`spool/*.jsonl`) 및 불량 레코드 격리(`quarantine/*.jsonl`) 저장소 모듈.

역할 및 책임:
- MariaDB 연결 장애·일시 오류·쓰기 큐 포화·종료 시 미처리 작업 발생 시 패킷과 설정을
  `fsync` 기반으로 로컬 디스크에 영구 기록해 유실 0건을 보장한다.
- DB 복구 후 가장 오래된 파일부터 시간순으로 안전하게 재적재(활성 파일 회전/분리)하고,
  DB 제약 위반 등 데이터 자체 오류 레코드는 재시도 루프를 막지 않도록 `quarantine/`으로 격리 보존한다.

주요 연동 대상:
- 로컬 파일 스토리지(`/data/spool`, `/data/spool/quarantine`), `app.config`(KST), `app.db_writer`, `app.main`.
"""

from __future__ import annotations

import json
import os
import threading
import time
from collections import Counter, deque
from datetime import datetime, timedelta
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
        """스풀 디렉터리를 초기화하고 활성 파일 회전 기준 레코드 수를 설정한다.

        Args:
            spool_dir: 스풀 JSONL 파일이 저장될 루트 디렉터리 경로.
            max_records_per_file: 단일 스풀 파일에 기록할 최대 레코드 수(도달 시 자동 회전).

        Side Effects:
            `spool_dir` 디렉터리가 없으면 생성한다.
        """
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
        """시간순 정렬이 보장되는 새 스풀 파일 경로(`spool_YYYYMMDD_HHMMSS_ffffff_PID_SEQ.jsonl`)를 생성한다."""
        self._seq += 1
        stamp = datetime.now(KST).strftime("%Y%m%d_%H%M%S_%f")
        return self.spool_dir / f"spool_{stamp}_{os.getpid()}_{self._seq:06d}.jsonl"

    def append(self, op: str, data: dict[str, Any]) -> Path:
        """스풀 파일에 작업 레코드 1건을 기록하고 `flush` + `os.fsync`까지 완료한다.

        Args:
            op: 작업 종류(`'packet'`, `'sensor_config'`, `'app_setting'` 등).
            data: 직렬화할 페이로드 dict.

        Returns:
            레코드가 기록된 스풀 파일의 `Path`.

        Side Effects:
            디스크에 JSONL 1줄을 추가하고 파일 디스크립터를 fsync한다.
        """
        record = {
            "op": op,
            "spooled_at": time.time(),
            "data": data,
        }
        line = json.dumps(record, ensure_ascii=False, separators=(",", ":")) + "\n"
        with self._lock:
            self.spool_dir.mkdir(parents=True, exist_ok=True)
            # 활성 파일이 없거나 파일당 최대 레코드 수에 도달하면 새 파일로 회전
            if self._active_path is None or self._active_count >= self.max_records_per_file:
                self._active_path = self._new_file_path()
                self._active_count = 0
            path = self._active_path
            with open(path, "a", encoding="utf-8") as fp:
                fp.write(line)
                fp.flush()
                os.fsync(fp.fileno())  # OS 페이지 캐시까지 디스크 반영(SIGKILL 유실 방지)
            self._active_count += 1
            return path

    def rotate(self) -> None:
        """현재 활성 스풀 파일 포인터를 해제(freeze)해 재적재 가능한 완료 파일로 확정한다.

        이후 들어오는 새 `append()` 호출은 별도의 새 파일에 기록되어 재적재/삭제 경합을 피한다.
        """
        with self._lock:
            self._active_path = None
            self._active_count = 0

    def list_pending_files(self, include_active: bool = True) -> list[Path]:
        """재적재 대기 중인 스풀 파일 목록을 시간순(파일명 오름차순)으로 반환한다.

        Args:
            include_active: False이면 현재 `append()` 중인 활성 파일을 제외해
                재적재 후 파일 삭제 시 신규 레코드가 함께 삭제되는 경합을 방지한다.

        Returns:
            비어 있지 않은 대기 `.jsonl` 파일 경로 리스트.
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
        """현재 디스크에 대기 중인 스풀 파일 개수를 반환한다."""
        return len(self.list_pending_files())

    def iter_records(self, path: Path) -> Iterator[tuple[int, dict[str, Any]]]:
        """스풀 파일의 JSONL 레코드를 줄 번호와 함께 순회한다.

        비정상 종료(SIGKILL 등)로 마지막 줄이 잘린 경우 해당 깨진 줄만 건너뛰고 정상 줄은 모두 복구한다.

        Args:
            path: 읽을 스풀 파일 경로.

        Yields:
            `(lineno, record_dict)` 튜플.
        """
        with open(path, "r", encoding="utf-8") as fp:
            for lineno, raw in enumerate(fp, 1):
                line = raw.strip()
                if not line:
                    continue
                try:
                    obj = json.loads(line)
                except json.JSONDecodeError:
                    # 크래시 도중 반쯤 써진 손상 라인은 무시하고 다음 라인 진행
                    continue
                if isinstance(obj, dict) and "op" in obj and isinstance(obj.get("data"), dict):
                    yield lineno, obj

    def quarantine(self, op: str, data: dict[str, Any], error: str) -> Path:
        """DB가 데이터 오류(CHECK 위반 등)로 거부한 레코드를 `quarantine/`에 fsync 보존한다.

        격리 파일은 자동 재적재·삭제 대상에서 제외되어 사후 원인 분석 및 수동 복구에 사용된다.

        Args:
            op: 원래 작업 종류(`'packet'`, `'csv_packet'`, `'sensor_config'`, `'app_setting'` 등).
            data: 거부된 원본 페이로드 dict.
            error: DB가 반환한 오류 메시지.

        Returns:
            기록된 일별 격리 파일(`quarantine_YYYYMMDD.jsonl`)의 `Path`.

        Side Effects:
            `quarantine/` 디렉터리를 생성하고 일별 JSONL 파일에 레코드를 fsync 기록한다.
        """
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

    def quarantine_summary(self, limit: int = 20) -> dict[str, Any]:
        """`quarantine/` 격리 파일 현황과 최근 격리 레코드를 읽기 전용으로 요약한다(관리자 조회용).

        파일은 지우거나 고치지 않는다. 기록 중인 파일의 반쯤 써진 마지막 줄은 건너뛴다.

        Args:
            limit: 돌려줄 최근 격리 레코드 수(1~100).

        Returns:
            `total`(전체 건수), `bytes`(전체 크기), `byOp`(작업 종류별 건수),
            `files`(일별 파일 목록, 최신순), `recent`(최근 레코드, 최신순),
            `sinceStart`(이번 기동 뒤 격리 건수), `dir`(격리 폴더 경로).
        """
        limit = max(1, min(int(limit), 100))
        files: list[dict[str, Any]] = []
        by_op: Counter[str] = Counter()
        recent: deque[dict[str, Any]] = deque(maxlen=limit)
        total = 0
        total_bytes = 0
        paths = sorted(self.quarantine_dir.glob("quarantine_*.jsonl")) if self.quarantine_dir.is_dir() else []
        for path in paths:
            count = 0
            try:
                size = path.stat().st_size
                with open(path, "r", encoding="utf-8", errors="replace") as fp:
                    for line in fp:
                        line = line.strip()
                        if not line:
                            continue
                        try:
                            obj = json.loads(line)
                        except ValueError:
                            continue
                        if not isinstance(obj, dict):
                            continue
                        count += 1
                        op = str(obj.get("op") or "")
                        by_op[op] += 1
                        recent.append(self._quarantine_item(obj, path.name))
            except OSError:
                continue
            total += count
            total_bytes += size
            files.append({"name": path.name, "records": count, "bytes": size,
                          "modifiedAt": datetime.fromtimestamp(path.stat().st_mtime, KST).isoformat(timespec="seconds")})
        files.reverse()
        return {
            "dir": str(self.quarantine_dir),
            "total": total,
            "bytes": total_bytes,
            "byOp": dict(by_op),
            "files": files,
            "recent": list(reversed(recent)),
            "sinceStart": self.quarantined_count(),
        }

    @staticmethod
    def _quarantine_item(obj: dict[str, Any], file_name: str) -> dict[str, Any]:
        """격리 레코드 1건을 화면 표시용으로 줄인다(긴 문자열·원본 HEX는 앞부분만)."""
        data = obj.get("data") if isinstance(obj.get("data"), dict) else {}

        def short(v: Any, n: int = 80) -> Any:
            if isinstance(v, str) and len(v) > n:
                return v[:n] + f"…(+{len(v) - n})"
            return v

        preview = {k: short(v) for k, v in list(data.items())[:12] if not isinstance(v, (dict, list))}
        return {
            "file": file_name,
            "op": str(obj.get("op") or ""),
            "quarantinedAt": str(obj.get("quarantined_at") or ""),
            "mac": str(data.get("mac") or ""),
            "error": short(str(obj.get("error") or ""), 300),
            "preview": preview,
        }

    def prune_quarantine(self, retention_days: int) -> list[str]:
        """보관 일수가 지난 날짜 격리 파일(`quarantine_YYYYMMDD.jsonl`)을 지운다.

        격리 파일은 DB 저장 실패의 오류 기록이다. 패킷 원본은 실시간 CSV에도 남아 있어
        `누적 CSV 가져오기`로 다시 넣을 수 있으므로, 오래된 파일은 자동으로 정리해 무한히 쌓이지 않게 한다.

        Args:
            retention_days: 오늘(KST)을 포함해 남길 일수. 0 이하이면 아무것도 지우지 않는다.

        Returns:
            지운 파일 이름 목록.
        """
        if retention_days <= 0 or not self.quarantine_dir.is_dir():
            return []
        cutoff = (datetime.now(KST) - timedelta(days=retention_days)).strftime("%Y%m%d")
        removed: list[str] = []
        with self._lock:
            for path in sorted(self.quarantine_dir.glob("quarantine_*.jsonl")):
                stamp = path.stem.removeprefix("quarantine_")
                if len(stamp) != 8 or not stamp.isdigit() or stamp >= cutoff:
                    continue
                try:
                    path.unlink()
                    removed.append(path.name)
                except OSError:
                    pass
        return removed

    def quarantined_count(self) -> int:
        """이번 프로세스 기동 이후 `quarantine/`에 격리된 누적 레코드 수를 반환한다."""
        with self._lock:
            return self._quarantined

    def remove(self, path: Path) -> None:
        """DB 커밋이 완료된 스풀 파일을 디스크에서 삭제한다.

        Args:
            path: 삭제할 스풀 파일 경로.

        Side Effects:
            파일이 활성 경로와 같으면 활성 포인터를 초기화하고 디스크에서 파일을 제거한다.
        """
        with self._lock:
            if self._active_path == path:
                self._active_path = None
                self._active_count = 0
            try:
                path.unlink(missing_ok=True)
            except OSError:
                pass
