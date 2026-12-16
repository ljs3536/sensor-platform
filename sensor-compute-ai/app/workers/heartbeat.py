"""백그라운드 작업 생존 신호(`worker_heartbeat`) 기록 도우미.

- 각 워커가 주기마다 `beat()`를 부르면 `worker_heartbeat` 1행이 갱신된다(DB 시계 기준).
- Spring은 이 행으로 "감시 중단"을 판정한다(통합-설계-보완사항 3.2): 경과 > max(4 × interval_s, 120초)면 중단.
- 신호 기록 실패(DB 순단 등)는 작업 자체를 멈추지 않도록 경고만 남긴다.
"""

from __future__ import annotations

import logging
import os
import socket
import threading
import time
from typing import Any

logger = logging.getLogger("sensor_compute_ai.heartbeat")


def process_label(role: str) -> str:
    """신호를 쓴 프로세스 표시(호스트명:역할). 웹/작업 분리 시 어느 컨테이너가 살아 있는지 구분용."""
    host = os.getenv("HOSTNAME") or socket.gethostname()
    return f"{host}:{role}"[:64]


class Heartbeat:
    """작업 1개의 생존 신호. `min_gap_s` 안에 다시 부르면 상태가 바뀌지 않는 한 건너뛴다(잦은 루프용)."""

    def __init__(self, db: Any, name: str, interval_s: float, role: str = "all", min_gap_s: float = 0.0) -> None:
        self.db = db
        self.name = name
        self.interval_s = float(interval_s)
        self.host = process_label(role)
        self.min_gap_s = float(min_gap_s)
        self._last_at = 0.0
        self._last_status = ""
        self._lock = threading.Lock()

    def beat(self, status: str = "ok", detail: Any = None, *, force: bool = False) -> None:
        now = time.monotonic()
        with self._lock:
            if not force and status == self._last_status and now - self._last_at < self.min_gap_s:
                return
            self._last_at = now
            self._last_status = status
        try:
            self.db.beat(self.name, self.interval_s, status, detail, self.host)
        except Exception as exc:  # noqa: BLE001 - 신호 실패로 작업을 멈추지 않는다
            logger.warning("heartbeat(%s) write failed: %s", self.name, exc)
