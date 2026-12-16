"""Phase C: ingestor → Spring 실시간 이벤트 푸시(`app.live_push.LivePusher`) 규칙.

- 비활성(주소 없음)이면 아무 것도 쌓지 않는다.
- 큐가 차면 가장 오래된 이벤트부터 버린다(수신 스레드는 막히지 않음).
- 전송 실패 시 그 묶음과 밀린 큐를 버리고 백오프 후 새 이벤트만 보낸다.
"""

from __future__ import annotations

import json
import sys
import threading
import time
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from app.live_push import LivePusher  # noqa: E402


class _Sink:
    def __init__(self) -> None:
        self.batches: list[list[dict]] = []
        self.fail = False
        self.event = threading.Event()

    def __call__(self, url: str, body: bytes, token: str, timeout: float) -> None:
        if self.fail:
            raise ConnectionError("spring down")
        assert token == "tok"
        self.batches.append(json.loads(body.decode("utf-8"))["events"])
        self.event.set()


class LivePusherTest(unittest.TestCase):
    def test_disabled_is_noop(self) -> None:
        p = LivePusher("", "tok")
        p.emit({"type": "log"})
        self.assertFalse(p.enabled)
        self.assertEqual(p.stats()["pending"], 0)

    def test_queue_drops_oldest_when_full(self) -> None:
        p = LivePusher("http://spring:8083", "tok", max_queue=3)
        for i in range(5):
            p.emit({"type": "packet", "i": i})
        self.assertEqual(p.stats()["dropped"], 2)
        self.assertEqual([e["i"] for e in p._take_batch()], [2, 3, 4])

    def test_sends_batches_and_discards_backlog_on_failure(self) -> None:
        sink = _Sink()
        p = LivePusher("http://spring:8083", "tok", flush_interval_s=0.01, sender=sink)
        p.start()
        try:
            p.emit({"type": "packet", "i": 1})
            p.emit({"type": "packet", "i": 2})
            self.assertTrue(sink.event.wait(2.0))
            self.assertEqual([e["i"] for b in sink.batches for e in b], [1, 2])
            self.assertTrue(p.url.endswith("/internal/live/events"))

            sink.fail = True
            sink.event.clear()
            p.emit({"type": "packet", "i": 3})
            deadline = time.time() + 2
            while p.stats()["failures"] == 0 and time.time() < deadline:
                time.sleep(0.01)
            self.assertEqual(p.stats()["failures"], 1)
            p.emit({"type": "packet", "i": 4})  # 백오프 중 쌓인 것
            sink.fail = False
            self.assertTrue(sink.event.wait(3.0))
            sent = [e["i"] for b in sink.batches for e in b]
            self.assertNotIn(3, sent, "실패한 묶음은 다시 보내지 않는다")
        finally:
            p.stop()


if __name__ == "__main__":
    unittest.main()
