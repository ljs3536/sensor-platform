"""실시간 모니터 이벤트를 Spring(`/internal/live/events`)으로 밀어 보내는 비동기 브리지 (Phase C).

설계(개발자-구현-가이드 1.5) — 수집 경로에 절대 영향을 주지 않는다:
- 수신 스레드는 `emit()`으로 크기 제한 큐(기본 1,000건)에 넣기만 한다. 큐가 차면 **가장 오래된 항목부터 버린다.**
- 전송 스레드 1개가 최대 `batch_max`건씩 묶어 짧은 타임아웃으로 POST한다.
- Spring이 응답하지 않으면 그 묶음과 밀린 큐를 버리고 백오프(1→2→5→10초)로 재시도만 한다.
  놓친 구간은 화면이 다시 연결될 때 Spring이 만드는 전체 스냅샷으로 복원된다.
- DB 쓰기 큐·스풀과는 완전히 분리되어 있다. 이벤트는 경량 메타만 담는다(파형 원본 없음).
  그래프 데이터는 Spring이 화면이 구독 중인 MAC에 대해서만 `/internal/ingestor/state?device=`로 가져간다.
- `SPRING_INTERNAL_URL`이 비어 있으면 아무 것도 하지 않는다(단독 실행·테스트).
"""

from __future__ import annotations

import json
import logging
import threading
import time
import urllib.request
from collections import deque
from typing import Any, Callable

logger = logging.getLogger("sensor_ingestor.live_push")

BACKOFF_S = (1.0, 2.0, 5.0, 10.0)


def _http_post(url: str, body: bytes, token: str, timeout_s: float) -> None:
    req = urllib.request.Request(
        url,
        data=body,
        headers={"Content-Type": "application/json", "X-Internal-Token": token},
        method="POST",
    )
    with urllib.request.urlopen(req, timeout=timeout_s) as resp:
        resp.read()


class LivePusher:
    """이벤트 큐 + 전송 스레드. `emit()`은 절대 막히지 않고 예외를 던지지 않는다."""

    def __init__(
        self,
        base_url: str,
        token: str,
        *,
        max_queue: int = 1000,
        batch_max: int = 200,
        flush_interval_s: float = 0.15,
        timeout_s: float = 1.0,
        sender: Callable[[str, bytes, str, float], None] = _http_post,
    ) -> None:
        self.url = f"{base_url.rstrip('/')}/internal/live/events" if base_url else ""
        self.token = token
        self.batch_max = batch_max
        self.flush_interval_s = flush_interval_s
        self.timeout_s = timeout_s
        self._send = sender
        self._queue: deque[dict[str, Any]] = deque(maxlen=max_queue)
        self._cond = threading.Condition()
        self._stop = threading.Event()
        self._thread: threading.Thread | None = None
        self.sent = 0
        self.dropped = 0
        self.failures = 0
        self.last_error = ""

    @property
    def enabled(self) -> bool:
        return bool(self.url)

    def start(self) -> None:
        if not self.enabled or (self._thread is not None and self._thread.is_alive()):
            return
        self._stop.clear()
        self._thread = threading.Thread(target=self._loop, name="live-push", daemon=True)
        self._thread.start()
        logger.info("LivePusher started -> %s", self.url)

    def stop(self, timeout: float = 2.0) -> None:
        self._stop.set()
        with self._cond:
            self._cond.notify_all()
        if self._thread is not None:
            self._thread.join(timeout=timeout)
        self._thread = None

    def emit(self, event: dict[str, Any]) -> None:
        """이벤트 1건 적재. 큐가 차 있으면 가장 오래된 항목이 밀려난다(deque maxlen)."""
        if not self.enabled:
            return
        with self._cond:
            if len(self._queue) == self._queue.maxlen:
                self.dropped += 1
            self._queue.append(event)
            self._cond.notify()

    def stats(self) -> dict[str, Any]:
        with self._cond:
            pending = len(self._queue)
        return {
            "enabled": self.enabled,
            "pending": pending,
            "sent": self.sent,
            "dropped": self.dropped,
            "failures": self.failures,
            "last_error": self.last_error,
        }

    def _take_batch(self) -> list[dict[str, Any]]:
        with self._cond:
            if not self._queue:
                self._cond.wait(timeout=1.0)
            if not self._queue:
                return []
        # 짧게 모아서 한 번에 보낸다(패킷 폭주 시 HTTP 요청 수 제한).
        time.sleep(self.flush_interval_s)
        with self._cond:
            batch = []
            while self._queue and len(batch) < self.batch_max:
                batch.append(self._queue.popleft())
            return batch

    def _loop(self) -> None:
        fail_streak = 0
        while not self._stop.is_set():
            batch = self._take_batch()
            if not batch:
                continue
            try:
                body = json.dumps({"events": batch}, ensure_ascii=False, separators=(",", ":"), default=str).encode("utf-8")
                self._send(self.url, body, self.token, self.timeout_s)
                self.sent += len(batch)
                fail_streak = 0
            except Exception as exc:  # noqa: BLE001 - 어떤 실패든 버리고 백오프
                self.failures += 1
                self.last_error = str(exc)[:200]
                with self._cond:
                    self.dropped += len(batch) + len(self._queue)
                    self._queue.clear()  # 밀린 실시간 데이터는 다시 보내지 않는다
                if fail_streak == 0:
                    logger.warning("live push failed (%s); retry with backoff", exc)
                delay = BACKOFF_S[min(fail_streak, len(BACKOFF_S) - 1)]
                fail_streak += 1
                if self._stop.wait(delay):
                    break
