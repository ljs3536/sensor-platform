"""Phase B(현장 감시·보관 삭제 Java 이전) 회귀 테스트 — compute 쪽.

- 기본값: compute는 site_watch·retention 워커를 만들지 않는다(Spring SiteWatchScheduler·RetentionScheduler가 담당).
- 되돌림: `SITE_WATCH_ENABLED`/`RETENTION_ENABLED`를 켜면 다시 만든다.
- 과도기 이중 실행 방지: 양쪽이 켜져 있어도 Spring과 같은 이름 잠금(`job_site_watch`, `job_retention`)을
  다른 프로세스가 쥐고 있으면 이번 회차를 건너뛰고 DB에 쓰지 않는다.
"""

from __future__ import annotations

import dataclasses
import os
import tempfile
import unittest
from datetime import datetime
from pathlib import Path
from unittest.mock import patch

from tests.test_phase2 import FakeDatabase, _make_settings  # noqa: E402  (pymysql 대체 포함)
from tests.test_phase_a import _OtherProcess

from app.config import Settings
from app.workers import retention_worker as retention_mod
from app.workers.retention_worker import RetentionWorker
from app.workers.site_watch_worker import LOCK_NAME as SITE_LOCK
from app.workers.site_watch_worker import SiteWatchWorker


class FlagDefaultsTest(unittest.TestCase):
    def test_env_flags_default_off_and_parse(self) -> None:
        with patch.dict(os.environ, {}, clear=False):
            os.environ.pop("SITE_WATCH_ENABLED", None)
            os.environ.pop("RETENTION_ENABLED", None)
            cfg = Settings.from_env()
            self.assertFalse(cfg.site_watch_enabled)
            self.assertFalse(cfg.retention_enabled)
        with patch.dict(os.environ, {"SITE_WATCH_ENABLED": "true", "RETENTION_ENABLED": "1"}):
            cfg = Settings.from_env()
            self.assertTrue(cfg.site_watch_enabled)
            self.assertTrue(cfg.retention_enabled)
        with patch.dict(os.environ, {"SITE_WATCH_ENABLED": "maybe"}):
            self.assertFalse(Settings.from_env().site_watch_enabled)

    def test_create_app_builds_workers_only_when_enabled(self) -> None:
        from app.main import create_app

        with tempfile.TemporaryDirectory() as tmp:
            base = _make_settings(Path(tmp), "all")
            app = create_app(base, db=FakeDatabase())  # type: ignore[arg-type]
            self.assertIsNone(app.state.site_watch_worker)
            self.assertIsNone(app.state.retention_worker)
            self.assertIsNotNone(app.state.auto_infer_worker)  # 다른 워커는 그대로(Phase D 전까지)

            on = dataclasses.replace(base, site_watch_enabled=True, retention_enabled=True)
            app = create_app(on, db=FakeDatabase())  # type: ignore[arg-type]
            self.assertIsNotNone(app.state.site_watch_worker)
            self.assertIsNotNone(app.state.retention_worker)

            api_only = dataclasses.replace(on, compute_role="api")
            app = create_app(api_only, db=FakeDatabase())  # type: ignore[arg-type]
            self.assertIsNone(app.state.site_watch_worker)
            self.assertIsNone(app.state.retention_worker)


class DualRunLockTest(unittest.TestCase):
    def test_site_watch_skips_while_spring_holds_lock(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            db = FakeDatabase()
            worker = SiteWatchWorker(_make_settings(Path(tmp)), db)  # type: ignore[arg-type]
            worker.is_receiver_connected = lambda: True  # type: ignore[method-assign]
            checked = []
            worker.check_once = lambda **kw: checked.append(1) or []  # type: ignore[method-assign]

            with _OtherProcess(db, SITE_LOCK):
                status, detail = worker.run_cycle()
            self.assertEqual((status, detail), ("skipped", {"reason": "locked"}))
            self.assertEqual(checked, [])
            self.assertNotIn("site_watch", db.beats)

            status, _ = worker.run_cycle()  # 잠금이 풀리면 정상 점검
            self.assertEqual(status, "ok")
            self.assertEqual(checked, [1])
            self.assertFalse(db.named_lock_in_use(SITE_LOCK), "점검 후 잠금 해제")

    def test_retention_skips_today_while_spring_holds_lock(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            db = FakeDatabase()
            db.save_setting("retention_days", {"days": 90})
            cfg = _make_settings(Path(tmp))
            worker = RetentionWorker(cfg, db)  # type: ignore[arg-type]
            fixed = datetime(2026, 12, 16, cfg.retention_run_hour, 0, 0)

            class _Stop:
                """`_loop`를 한 바퀴만 돌린다."""

                def __init__(self) -> None:
                    self.n = 0

                def wait(self, _t: float) -> bool:
                    self.n += 1
                    return self.n > 1

                def is_set(self) -> bool:
                    return False

            with patch.object(retention_mod, "now_kst", return_value=fixed):
                with _OtherProcess(db, retention_mod.LOCK_NAME):
                    worker._stop = _Stop()  # type: ignore[assignment]
                    worker._loop()
                self.assertEqual(db.deleted_batches, [])
                self.assertEqual(worker._last_run_date, "2026-12-16")

                worker._last_run_date = ""
                worker._stop = _Stop()  # type: ignore[assignment]
                worker._loop()
                self.assertEqual(db.deleted_batches, [(90, cfg.retention_batch_size)])


if __name__ == "__main__":
    unittest.main()
