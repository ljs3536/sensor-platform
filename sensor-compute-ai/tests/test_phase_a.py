"""Phase A(통합-설계-보완사항 7장) 회귀 테스트.

- 작업 생존 신호(`worker_heartbeat`): 감시 워커는 수신기 끊김으로 점검을 보류해도 신호를 남긴다.
- 웹/작업 분리(`COMPUTE_ROLE=api|worker`) 경합 보완:
  * 다른 프로세스가 통계 계산 잠금을 쥐고 있으면 증분 집계는 이번 주기를 건너뛴다.
  * 다른 프로세스가 재집계 중이면 재집계 요청은 거절(409)되고, 상태 조회는 어느 프로세스에서든 '재집계 중'.
  * 고아 학습 정리는 학습을 돌리는 api 역할만 한다(worker 역할 기동 시 학습 행을 건드리지 않음).
"""

from __future__ import annotations

import tempfile
import threading
import time
import unittest
from pathlib import Path
from unittest.mock import patch

from tests.test_phase2 import FakeDatabase, _make_settings  # noqa: E402  (pymysql 대체 포함)

from app.workers.heartbeat import Heartbeat
from app.workers.site_watch_worker import SiteWatchWorker
from app.workers.stats_worker import LOCK_COMPUTE, LOCK_REBUILD, StatsWorker


class _OtherProcess:
    """다른 프로세스를 흉내 내는 스레드: 이름 잠금을 쥐고 신호가 올 때까지 놓지 않는다."""

    def __init__(self, db: FakeDatabase, lock: str) -> None:
        self.db, self.lock = db, lock
        self.held = threading.Event()
        self.release = threading.Event()
        self.thread = threading.Thread(target=self._run, daemon=True)

    def _run(self) -> None:
        assert self.db.try_named_lock(self.lock, 1.0)
        self.held.set()
        self.release.wait(5.0)
        self.db.release_named_lock(self.lock)

    def __enter__(self) -> "_OtherProcess":
        self.thread.start()
        assert self.held.wait(2.0)
        return self

    def __exit__(self, *exc: object) -> None:
        self.release.set()
        self.thread.join(2.0)


class HeartbeatTest(unittest.TestCase):
    def test_throttle_and_failure_tolerance(self) -> None:
        db = FakeDatabase()
        hb = Heartbeat(db, "auto_infer", 5, "worker", min_gap_s=60)
        hb.beat("ok", {"n": 1})
        hb.beat("ok", {"n": 2})  # 같은 상태 + 간격 안 → 건너뜀
        self.assertEqual(db.beats["auto_infer"]["detail"], {"n": 1})
        hb.beat("error", {"n": 3})  # 상태가 바뀌면 바로 기록
        self.assertEqual(db.beats["auto_infer"]["status"], "error")
        self.assertTrue(db.beats["auto_infer"]["host"].endswith(":worker"))

        class Broken:
            def beat(self, *a: object, **k: object) -> None:
                raise RuntimeError("db down")

        Heartbeat(Broken(), "x", 1).beat("ok")  # 예외가 밖으로 나오지 않아야 함

    def test_site_watch_beats_even_when_receiver_down(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            db = FakeDatabase()
            worker = SiteWatchWorker(_make_settings(Path(tmp)), db, notifiers=[])
            with patch.object(worker, "is_receiver_connected", return_value=False):
                status, _ = worker.run_cycle()
            self.assertEqual(status, "receiver_down")
            self.assertEqual(db.beats["site_watch"]["status"], "receiver_down")
            self.assertEqual(db.beats["site_watch"]["interval_s"], 60.0)

            with patch.object(worker, "is_receiver_connected", return_value=True), patch.object(worker, "check_once", return_value=[{"x": 1}]):
                status, detail = worker.run_cycle()
            self.assertEqual((status, detail), ("ok", {"events": 1}))

            with patch.object(worker, "is_receiver_connected", side_effect=RuntimeError("boom")):
                status, _ = worker.run_cycle()
            self.assertEqual(status, "error")


class StatsSplitTest(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = tempfile.TemporaryDirectory()
        self.db = FakeDatabase()
        FakeDatabase._named_locks.clear()
        self.worker = StatsWorker(_make_settings(Path(self.tmp.name), "api"), self.db)

    def tearDown(self) -> None:
        FakeDatabase._named_locks.clear()
        self.tmp.cleanup()

    def test_incremental_skips_while_other_process_computes(self) -> None:
        with _OtherProcess(self.db, LOCK_COMPUTE):
            self.assertEqual(self.worker.update_vibration(full_rebuild=False), {"skipped": "busy"})
            self.assertEqual(self.worker.update_ultrasonic(full_rebuild=False), {"skipped": "busy"})
        self.assertNotIn(LOCK_COMPUTE, FakeDatabase._named_locks)

    def test_rebuild_rejected_and_status_shared_across_processes(self) -> None:
        self.db.beat("stats_rebuild", 60, "running", {"target": "vibration"})
        with _OtherProcess(self.db, LOCK_REBUILD):
            self.assertFalse(self.worker.trigger_rebuild_async("all"))
            st = self.worker.status()
            self.assertTrue(st["rebuilding"])
            self.assertEqual(st["rebuild_target"], "vibration")
        # 거절 뒤 로컬 상태가 풀려 있어야 다음 요청이 가능
        deadline = time.monotonic() + 2
        while self.worker._rebuilding and time.monotonic() < deadline:
            time.sleep(0.01)
        self.assertFalse(self.worker._rebuilding)
        self.assertFalse(self.worker.status()["rebuilding"])

    def test_rebuild_runs_and_releases_lock(self) -> None:
        calls: list[str] = []

        def fake_update(kind: str):
            def run(full_rebuild: bool = False) -> dict:
                calls.append(f"{kind}:{full_rebuild}")
                return {}
            return run

        with patch.object(self.worker, "update_vibration", fake_update("v")), patch.object(self.worker, "update_ultrasonic", fake_update("u")):
            self.assertTrue(self.worker.trigger_rebuild_async("all"))
            deadline = time.monotonic() + 2
            while self.worker._rebuilding and time.monotonic() < deadline:
                time.sleep(0.01)
        self.assertEqual(calls, ["v:True", "u:True"])
        self.assertNotIn(LOCK_REBUILD, FakeDatabase._named_locks)
        self.assertEqual(self.db.beats["stats_rebuild"]["status"], "ok")


class StartupCleanupRoleTest(unittest.TestCase):
    def test_only_api_role_cleans_orphan_training(self) -> None:
        import asyncio

        from app.main import create_app

        async def run_lifespan(app) -> None:
            async with app.router.lifespan_context(app):
                pass

        for role, expected in (("worker", 0), ("api", 1), ("all", 1)):
            with tempfile.TemporaryDirectory() as tmp:
                db = FakeDatabase()
                cfg = _make_settings(Path(tmp), role)
                app = create_app(cfg, db=db)  # type: ignore[arg-type]
                calls = []
                app.state.ai_service.startup_cleanup = lambda: calls.append(1) or {}  # type: ignore[method-assign]
                for name in ("stats_worker", "site_watch_worker", "retention_worker", "auto_infer_worker"):
                    w = getattr(app.state, name)
                    if w is not None:
                        w.start = lambda: None  # 백그라운드 스레드는 띄우지 않는다
                asyncio.run(run_lifespan(app))
                self.assertEqual(len(calls), expected, role)


if __name__ == "__main__":
    unittest.main()
