"""AI 추론·학습 서브프로세스 워커 풀 관리자 및 단위 테스트용 Mock 워커 풀.

역할 및 책임:
- PyTorch/Lightning 실행을 FastAPI 메인 프로세스와 격리된 장기 실행 서브프로세스(`worker_infer`, `worker_train`) 풀로
  관리해 GIL 경합·메모리 누수·크래시 전파를 차단한다.
- 표준입출력(`stdin`/`stdout`) JSONL 파이프와 백그라운드 리더 스레드(`_pump`)로 타임아웃 감시,
  비정상 종료 시 자동 재시작, 특정 `location` 학습 작업의 즉시 취소(`cancel` -> 프로세스 kill 후 교체)를 지원한다.
- `USE_MOCK_AI=true` 테스트 환경에서 PyTorch 없이 동일 인터페이스로 동작하는 `MockWorkerPool`을 제공한다.

주요 연동 대상:
- `app.ai.ai_service.AiService`, `app.ai.worker_infer`, `app.ai.worker_train`, OS 서브프로세스(`subprocess.Popen`).
"""

from __future__ import annotations

import json
import logging
import os
import queue
import subprocess
import sys
import threading
import time
from collections import deque
from pathlib import Path
from typing import Any

import numpy as np

logger = logging.getLogger("sensor_ai.worker_pool")

ROOT_DIR = Path(__file__).resolve().parents[2]


def _spawn_worker(full_module_name: str) -> subprocess.Popen[str]:
    """지정 워커 모듈(`app.ai.worker_infer` 또는 `app.ai.worker_train`)을 `--stdin` 서브프로세스로 기동한다.

    `OMP_NUM_THREADS`/`MKL_NUM_THREADS`/`OPENBLAS_NUM_THREADS`를 기본 2로 제한해 다중 워커 CPU 과점유를 방지한다.
    """
    env = dict(os.environ)
    env["PYTHONIOENCODING"] = "utf-8"
    existing_pypath = env.get("PYTHONPATH", "").strip()
    env["PYTHONPATH"] = f"{ROOT_DIR}{os.pathsep}{existing_pypath}" if existing_pypath else str(ROOT_DIR)
    env.setdefault("OMP_NUM_THREADS", "2")
    env.setdefault("MKL_NUM_THREADS", "2")
    env.setdefault("OPENBLAS_NUM_THREADS", "2")

    worker_code = (
        "import sys, importlib; "
        "module_name = sys.argv.pop(1); "
        "sys.argv[0] = module_name; "
        "module = importlib.import_module(module_name); "
        "module.main()"
    )
    return subprocess.Popen(
        [sys.executable, "-c", worker_code, full_module_name, "--stdin"],
        stdin=subprocess.PIPE,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
        encoding="utf-8",
        errors="replace",
        bufsize=1,
        cwd=str(ROOT_DIR),
        env=env,
    )


class _SubprocessWorker:
    """단일 장기 실행 AI 서브프로세스와 비동기 `stdout` 펌프 스레드·라인 큐를 감싸는 래퍼."""

    def __init__(self, module_name: str) -> None:
        """서브프로세스를 스폰하고 `stdout`을 논블로킹 큐(`self.lines`)로 전달하는 데몬 스레드를 시작한다."""
        self.module_name = module_name
        self.killed = False
        self.proc = _spawn_worker(module_name)
        self.lines: queue.Queue[str | None] = queue.Queue()
        threading.Thread(target=self._pump, args=(self,), daemon=True).start()

    @staticmethod
    def _pump(worker: "_SubprocessWorker") -> None:
        """서브프로세스 `stdout`을 한 줄씩 읽어 큐에 넣고, 종료 시 센티넬 `None`을 전달한다."""
        recent: deque[str] = deque(maxlen=20)
        try:
            assert worker.proc.stdout is not None
            for line in worker.proc.stdout:
                text = line.strip()
                if text:
                    recent.append(text)
                worker.lines.put(line)
        except Exception:
            pass
        finally:
            if not worker.killed:
                code = worker.proc.poll()
                tail = " | ".join(recent) if recent else "(출력 없음)"
                logger.warning("%s 워커 예기치 않은 종료(code=%s): %s", worker.module_name, code, tail)
            worker.lines.put(None)

    def alive(self) -> bool:
        """서브프로세스가 아직 실행 중이면 `True`를 반환한다."""
        return self.proc.poll() is None

    def kill(self) -> None:
        """서브프로세스를 강제 종료하고 파이프 핸들(`stdin`, `stdout`)을 정리한다."""
        self.killed = True
        try:
            self.proc.kill()
        except Exception:
            pass
        try:
            self.proc.wait(timeout=5)
        except Exception:
            pass
        for stream in (self.proc.stdin, self.proc.stdout):
            if stream is not None:
                try:
                    stream.close()
                except Exception:
                    pass


class WorkerPool:
    """서브프로세스 워커 묶음. 요청 취소(cancel) 시 해당 프로세스만 즉시 종료 후 교체한다."""

    def __init__(self, module_name: str, pool_size: int, timeout: float) -> None:
        """`pool_size`개의 워커 서브프로세스를 미리 기동하고 유휴 인덱스 큐를 초기화한다."""
        self.module_name = module_name
        self.timeout = float(timeout)
        self.workers = [_SubprocessWorker(module_name) for _ in range(pool_size)]
        self.idle: queue.Queue[int] = queue.Queue()
        for idx in range(pool_size):
            self.idle.put(idx)
        self.state_lock = threading.Lock()
        self.running: dict[str, tuple[int, _SubprocessWorker]] = {}
        self.cancelled: set[str] = set()

    def _restart(self, idx: int) -> None:
        """지정 슬롯(`idx`)의 기존 워커를 강제 종료하고 새 서브프로세스로 교체한다."""
        self.workers[idx].kill()
        self.workers[idx] = _SubprocessWorker(self.module_name)

    def alive_count(self) -> int:
        """현재 살아 있는 워커 서브프로세스 수를 반환한다(`/health/ready` 확인용)."""
        return sum(1 for w in self.workers if w.alive())

    def total_count(self) -> int:
        """풀에 구성된 전체 워커 슬롯 수를 반환한다."""
        return len(self.workers)

    def cancel(self, location: str) -> bool:
        """지정 `location`(모델 `file_key`) 작업을 수행 중인 워커를 즉시 종료해 작업을 취소한다."""
        with self.state_lock:
            entry = self.running.get(location)
            if entry is None:
                return False
            _, worker = entry
            self.cancelled.add(location)
            worker.killed = True
            try:
                worker.proc.kill()
            except Exception:
                pass
        worker.kill()
        return True

    def running_locations(self) -> list[str]:
        """현재 워커가 처리 중인 `location` 키 목록을 정렬해 반환한다."""
        with self.state_lock:
            return sorted(self.running)

    def _was_cancelled(self, location: str) -> bool:
        """해당 `location`에 취소 플래그가 설정되었는지 스레드 안전하게 조회한다."""
        with self.state_lock:
            return bool(location) and location in self.cancelled

    def _run(self, idx: int, payload: dict[str, Any], location: str) -> dict[str, Any]:
        """할당된 워커 슬롯(`idx`)에 JSON 요청을 전송하고 `ok` 키가 포함된 응답 JSON을 대기·파싱한다."""
        worker = self.workers[idx]
        if not worker.alive():
            self._restart(idx)
            worker = self.workers[idx]

        # 이전 요청에서 남은 잔여 로그 줄을 비우고, EOF(None) 발견 시 워커를 재시작한다.
        while True:
            try:
                left = worker.lines.get_nowait()
            except queue.Empty:
                break
            if left is None:
                self._restart(idx)
                worker = self.workers[idx]
                break

        if location:
            with self.state_lock:
                self.running[location] = (idx, worker)

        try:
            assert worker.proc.stdin is not None
            worker.proc.stdin.write(json.dumps(payload) + "\n")
            worker.proc.stdin.flush()
        except Exception as exc:
            if self._was_cancelled(location):
                return {"ok": False, "error": "CANCELLED", "cancelled": True}
            self._restart(idx)
            return {"ok": False, "error": f"WORKER_WRITE_FAILED: {exc}"}

        # 마감 시각(deadline)까지 1초 단위로 폴링하며 유효한 JSON 응답 행만 추출한다(비JSON 경고 로그 무시).
        deadline = time.monotonic() + self.timeout
        while True:
            remain = deadline - time.monotonic()
            if remain <= 0:
                logger.warning("%s[%d] %.0f초 타임아웃 -> 워커 재시작", self.module_name, idx, self.timeout)
                self._restart(idx)
                return {"ok": False, "error": f"TIMEOUT({self.timeout:.0f}s)"}
            try:
                line = worker.lines.get(timeout=min(remain, 1.0))
            except queue.Empty:
                continue
            if line is None:
                if self._was_cancelled(location):
                    return {"ok": False, "error": "CANCELLED", "cancelled": True}
                self._restart(idx)
                return {"ok": False, "error": "WORKER_DIED"}
            output = line.strip()
            if output.startswith("{") and output.endswith("}"):
                try:
                    parsed = json.loads(output)
                    if isinstance(parsed, dict) and "ok" in parsed:
                        return parsed
                except ValueError:
                    pass

    def process(self, payload: dict[str, Any]) -> dict[str, Any]:
        """유휴 워커를 대여해 `payload`를 실행하고 종료 후 상태 정리 및 죽은 워커 자동 복구 후 반환한다."""
        location = str(payload.get("location") or "") if isinstance(payload, dict) else ""
        try:
            idx = self.idle.get(timeout=self.timeout)
        except queue.Empty:
            return {"ok": False, "error": f"BUSY: {self.module_name} 워커가 모두 사용 중"}
        if location:
            with self.state_lock:
                self.running[location] = (idx, self.workers[idx])
                self.cancelled.discard(location)
        try:
            return self._run(idx, payload, location)
        except Exception as exc:
            if self._was_cancelled(location):
                return {"ok": False, "error": "CANCELLED", "cancelled": True}
            self._restart(idx)
            return {"ok": False, "error": str(exc)}
        finally:
            if location:
                with self.state_lock:
                    entry = self.running.get(location)
                    if entry is not None and entry[0] == idx:
                        del self.running[location]
                    self.cancelled.discard(location)
            try:
                if not self.workers[idx].alive():
                    self._restart(idx)
            except Exception as exc:
                logger.warning("%s[%d] 재시작 실패: %s", self.module_name, idx, exc)
            finally:
                self.idle.put(idx)

    def shutdown(self) -> None:
        """풀에 속한 모든 워커 서브프로세스를 종료한다."""
        for w in self.workers:
            w.kill()


class MockWorkerPool:
    """PyTorch 미설치 로컬 단위 테스트용 경량 모의 워커 풀 (USE_MOCK_AI=true)."""

    def __init__(self, mode: str, pool_size: int = 1, train_delay_s: float = 0.05) -> None:
        """모드(`infer` 또는 `train`), 가상 풀 크기, 모의 학습 지연 시간(초)을 초기화한다."""
        self.mode = mode
        self._pool_size = pool_size
        self._train_delay_s = train_delay_s
        self._lock = threading.Lock()
        self._cancel_events: dict[str, threading.Event] = {}

    def alive_count(self) -> int:
        """항상 설정된 가상 워커 수(`_pool_size`)를 반환한다."""
        return self._pool_size

    def total_count(self) -> int:
        """설정된 전체 가상 워커 수를 반환한다."""
        return self._pool_size

    def cancel(self, location: str) -> bool:
        """지정 `location`의 모의 학습 취소 이벤트를 설정한다."""
        with self._lock:
            ev = self._cancel_events.get(location)
            if ev is None:
                return False
            ev.set()
            return True

    def running_locations(self) -> list[str]:
        """현재 모의 학습 중인 `location` 목록을 반환한다."""
        with self._lock:
            return sorted(self._cancel_events.keys())

    def process(self, payload: dict[str, Any]) -> dict[str, Any]:
        """`infer` 모드에서는 320빈 결정적 점수를, `train` 모드에서는 더미 모델 파일과 통계를 생성한다."""
        location = str(payload.get("location") or "")
        if self.mode == "infer" and payload.get("arch") == "vib_protonet":
            data = payload["sensorData"]
            ratios = {f"C{i}": float(np.std(np.asarray(r, dtype=np.float64))) for i, r in enumerate(data)}
            detail = {k: {"score": v, "threshold": 1.0, "ratio": v} for k, v in ratios.items()}
            return {"ok": True, "location": location, "arch": "vib_protonet", "score": max(ratios.values()),
                    "detail": {"channels": detail}}
        if self.mode == "infer":
            parts = [float(p) for p in str(payload["sensorData"]).split("|") if p.strip()]
            arr = np.asarray(parts, dtype=np.float64)
            if arr.size != 320:
                return {"ok": False, "error": f"expected 320 bins, got {arr.size}"}
            score = float(np.std(arr) + abs(float(np.mean(arr)) - 1.0) * 0.05)
            return {"ok": True, "location": location, "prototypeReady": True, "score": score}

        ev = threading.Event()
        with self._lock:
            self._cancel_events[location] = ev
        try:
            if ev.wait(self._train_delay_s):
                return {"ok": False, "error": "CANCELLED", "cancelled": True}
            save_url = Path(payload["saveUrl"])
            save_url.mkdir(parents=True, exist_ok=True)
            (save_url / f"{location}.ckpt").write_bytes(b"MOCK_CKPT")
            np.save(str(save_url / f"{location}_prototype.npy"), np.zeros((1, 320), dtype=np.float32))
            vals = [0.004, 0.006, 0.005, 0.007]
            th = float(max(vals) * 1.3)
            if payload.get("arch") in ("vib_protonet", "ultra_hoko", "vib_hoko"):
                vals = [0.4, 0.6, 0.5, 0.7]
                th = 1.0
            return {
                "ok": True,
                "location": location,
                "count": len(vals),
                "trainCount": max(3, len(payload["sensorData"]) - len(vals)),
                "valCount": len(vals),
                "scores": vals,
                "min": min(vals),
                "max": max(vals),
                "mean": float(np.mean(vals)),
                "std": float(np.std(vals)),
                "threshold": th,
            }
        finally:
            with self._lock:
                self._cancel_events.pop(location, None)

    def shutdown(self) -> None:
        pass
