"""AI 서브프로세스 워커 풀 (추론/학습 프로세스 격리, 취소, 자동 재시작, 테스트용 Mock 풀 지원)."""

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

logger = logging.getLogger("sensor_compute_ai.worker_pool")

ROOT_DIR = Path(__file__).resolve().parents[2]


def _spawn_worker(full_module_name: str) -> subprocess.Popen[str]:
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
    def __init__(self, module_name: str) -> None:
        self.module_name = module_name
        self.killed = False
        self.proc = _spawn_worker(module_name)
        self.lines: queue.Queue[str | None] = queue.Queue()
        threading.Thread(target=self._pump, args=(self,), daemon=True).start()

    @staticmethod
    def _pump(worker: "_SubprocessWorker") -> None:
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
        return self.proc.poll() is None

    def kill(self) -> None:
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
        self.workers[idx].kill()
        self.workers[idx] = _SubprocessWorker(self.module_name)

    def alive_count(self) -> int:
        return sum(1 for w in self.workers if w.alive())

    def total_count(self) -> int:
        return len(self.workers)

    def cancel(self, location: str) -> bool:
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
        with self.state_lock:
            return sorted(self.running)

    def _was_cancelled(self, location: str) -> bool:
        with self.state_lock:
            return bool(location) and location in self.cancelled

    def _run(self, idx: int, payload: dict[str, Any], location: str) -> dict[str, Any]:
        worker = self.workers[idx]
        if not worker.alive():
            self._restart(idx)
            worker = self.workers[idx]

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
        for w in self.workers:
            w.kill()


class MockWorkerPool:
    """PyTorch 미설치 로컬 단위 테스트용 경량 모의 워커 풀 (USE_MOCK_AI=true)."""

    def __init__(self, mode: str, pool_size: int = 1, train_delay_s: float = 0.05) -> None:
        self.mode = mode
        self._pool_size = pool_size
        self._train_delay_s = train_delay_s
        self._lock = threading.Lock()
        self._cancel_events: dict[str, threading.Event] = {}

    def alive_count(self) -> int:
        return self._pool_size

    def total_count(self) -> int:
        return self._pool_size

    def cancel(self, location: str) -> bool:
        with self._lock:
            ev = self._cancel_events.get(location)
            if ev is None:
                return False
            ev.set()
            return True

    def running_locations(self) -> list[str]:
        with self._lock:
            return sorted(self._cancel_events.keys())

    def process(self, payload: dict[str, Any]) -> dict[str, Any]:
        location = str(payload.get("location") or "")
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
