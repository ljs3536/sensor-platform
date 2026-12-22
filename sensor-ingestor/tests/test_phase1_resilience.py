"""DbWriter 장애 분류·격리·비동기 설정 저장 회귀 테스트.

- MariaDB CHECK 위반(4025)처럼 PyMySQL이 OperationalError로 올리는 데이터 오류는
  연결 장애로 오판하지 않고 quarantine 으로 격리해야 한다.
- 불량 레코드가 섞인 스풀 파일은 정상 레코드만 재적재하고 파일을 비워야 한다(재적재 영구 정지 방지).
- 이전 버전이 스풀에 남긴 packet_error 레코드는 스풀 파일과 함께 지워지지 않고 quarantine 으로 옮겨야 한다.
- submit_setting 은 DB 장애 중에도 호출 스레드를 막지 않고, 복구 후 최신 값으로 기록해야 한다.
"""

from __future__ import annotations

import json
import tempfile
import time
import unittest
from pathlib import Path
from typing import Any
from unittest.mock import patch

from test_phase1_service import (  # noqa: E402  (pymysql 스텁 설정 포함)
    FakeConnection,
    FakeCursor,
    FakeMariaDBState,
    _make_settings,
    _make_ultra_hex,
    pymysql,
)

from app.db_writer import DbWriter, _normalize_packet_record
from app.spool import SpoolStore

BAD_MAC = "BADMAC000001"


class CheckViolationCursor(FakeCursor):
    """BAD_MAC 패킷 INSERT 시 MariaDB CHECK 위반(4025)을 OperationalError로 던진다(PyMySQL 실제 동작)."""

    def execute(self, sql: str, params: Any = None) -> int:
        if " ".join(sql.split()).startswith("INSERT INTO packet") and params and params[0] == BAD_MAC:
            raise pymysql.err.OperationalError(4025, "CONSTRAINT `chk_packet_type` failed")
        return super().execute(sql, params)


class CheckViolationConnection(FakeConnection):
    def cursor(self) -> FakeCursor:
        if self.state.down:
            raise pymysql.err.OperationalError(2003, "Simulated MariaDB down")
        return CheckViolationCursor(self.state)


def _packet(mac: str, i: int) -> dict[str, Any]:
    return {
        "device": mac,
        "kind": "ULTRASONIC",
        "axis": "H",
        "seq": f"{i:02X}",
        "tick": str(5000 + i),
        "sensor_data": _make_ultra_hex(0.5),
        "received_at": f"2026-12-14 18:10:{i:02d}.000",
    }


def _wait(predicate, timeout: float = 5.0) -> bool:
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if predicate():
            return True
        time.sleep(0.02)
    return predicate()


class TestDataErrorQuarantine(unittest.TestCase):
    def _writer(self, tmp: str, fake_db: FakeMariaDBState) -> tuple[DbWriter, SpoolStore]:
        cfg = _make_settings(Path(tmp))
        spool = SpoolStore(cfg.spool_dir)

        def fake_connect(settings: Any, autocommit: bool = False, **_kw: Any) -> FakeConnection:
            if fake_db.down:
                raise pymysql.err.OperationalError(2003, "Simulated MariaDB down")
            return CheckViolationConnection(fake_db)

        patcher = patch("app.db_writer._connect_mariadb", side_effect=fake_connect)
        patcher.start()
        self.addCleanup(patcher.stop)
        writer = DbWriter(cfg, spool)
        self.addCleanup(writer.shutdown)
        self.assertTrue(writer.flush(timeout=5.0))
        return writer, spool

    def test_check_violation_is_quarantined_not_spooled(self) -> None:
        fake_db = FakeMariaDBState()
        with tempfile.TemporaryDirectory() as tmp:
            writer, spool = self._writer(tmp, fake_db)
            writer.submit_packet(_packet(BAD_MAC, 1))
            writer.submit_packet(_packet("AA586F312070", 2))
            self.assertTrue(writer.flush(timeout=5.0))

            stats = writer.stats()
            self.assertTrue(stats["db_ok"], "데이터 오류로 DB 연결 끊김 상태가 되면 안 된다")
            self.assertEqual(stats["packets_spooled"], 0)
            self.assertEqual(stats["packets_quarantined"], 1)
            self.assertEqual(spool.pending_count(), 0)
            self.assertEqual([p["mac"] for p in fake_db.packets], ["AA586F312070"])

            qfiles = list(spool.quarantine_dir.glob("*.jsonl"))
            self.assertEqual(len(qfiles), 1)
            entry = json.loads(qfiles[0].read_text(encoding="utf-8").splitlines()[0])
            self.assertEqual(entry["op"], "packet")
            self.assertEqual(entry["data"]["mac"], BAD_MAC)
            self.assertIn("4025", entry["error"])

    def test_poison_record_in_spool_does_not_block_replay(self) -> None:
        fake_db = FakeMariaDBState()
        with tempfile.TemporaryDirectory() as tmp:
            writer, spool = self._writer(tmp, fake_db)
            # DB 장애 중 쌓인 스풀 파일에 불량 레코드 1건 + 정상 3건 + 이전 버전 packet_error 1건
            fake_db.down = True
            spool.append("packet", _normalize_packet_record(_packet("AA586F312070", 1)))
            spool.append("packet", _normalize_packet_record(_packet(BAD_MAC, 2)))
            spool.append("packet", _normalize_packet_record(_packet("AA586F312070", 3)))
            spool.append("packet_error", {"error": "old", "record": _normalize_packet_record(_packet(BAD_MAC, 4))})
            spool.append("packet", _normalize_packet_record(_packet("AA586F312070", 5)))
            spool.rotate()
            fake_db.down = False

            self.assertTrue(writer.flush(timeout=5.0))
            self.assertEqual(spool.pending_count(), 0, "불량 레코드가 있어도 스풀 파일은 처리 후 삭제돼야 한다")
            ticks = sorted(p["tick"] for p in fake_db.packets)
            self.assertEqual(ticks, ["5001", "5003", "5005"])
            self.assertEqual(writer.stats()["packets_quarantined"], 2)
            self.assertTrue(writer.is_db_ok())


class TestConnectionErrorClassification(unittest.TestCase):
    def test_classification(self) -> None:
        fake_db = FakeMariaDBState()
        with tempfile.TemporaryDirectory() as tmp:
            cfg = _make_settings(Path(tmp))
            with patch("app.db_writer._connect_mariadb", return_value=FakeConnection(fake_db)):
                writer = DbWriter(cfg, SpoolStore(cfg.spool_dir))
                try:
                    self.assertTrue(writer.flush(timeout=5.0))
                    err = pymysql.err.OperationalError
                    self.assertTrue(writer._is_connection_error(err(2013, "Lost connection")))
                    self.assertTrue(writer._is_connection_error(err(1205, "Lock wait timeout")))
                    # MariaDB 11.8 스냅샷 격리 충돌: 데이터 문제가 아니라 다시 시도하면 되는 오류
                    self.assertTrue(writer._is_connection_error(err(1020, "Record has changed since last read")))
                    self.assertTrue(writer._is_connection_error(err(1146, "Table doesn't exist")))
                    self.assertTrue(writer._is_connection_error(ConnectionResetError()))
                    # 서버가 살아 있는데 거부한 문장 -> 데이터 오류
                    self.assertFalse(writer._is_connection_error(err(4025, "CONSTRAINT failed")))
                    self.assertFalse(writer._is_connection_error(err(1292, "Incorrect datetime value")))
                    self.assertFalse(writer._is_connection_error(KeyError("mac")))
                    # 같은 오류라도 연결이 죽어 있으면 연결 장애
                    fake_db.down = True
                    self.assertTrue(writer._is_connection_error(err(4025, "CONSTRAINT failed")))
                finally:
                    fake_db.down = False
                    writer.shutdown()


class TestAsyncSetting(unittest.TestCase):
    def test_submit_setting_never_blocks_and_flushes_after_recovery(self) -> None:
        fake_db = FakeMariaDBState()

        def fake_connect(settings: Any, autocommit: bool = False, **_kw: Any) -> FakeConnection:
            if fake_db.down:
                raise pymysql.err.OperationalError(2003, "Simulated MariaDB down")
            return FakeConnection(fake_db)

        with tempfile.TemporaryDirectory() as tmp:
            cfg = _make_settings(Path(tmp))
            with patch("app.db_writer._connect_mariadb", side_effect=fake_connect):
                writer = DbWriter(cfg, SpoolStore(cfg.spool_dir))
                try:
                    self.assertTrue(writer.flush(timeout=5.0))
                    fake_db.down = True
                    self.assertTrue(_wait(lambda: (writer.submit_packet(_packet("AA586F312070", 1)) or not writer.is_db_ok())))

                    began = time.monotonic()
                    for i in range(50):
                        writer.submit_setting("ultra_collect_pending", {"AA586F312070": {"packets": i}})
                    self.assertLess(time.monotonic() - began, 0.5, "DB 장애 중에도 호출 스레드를 막으면 안 된다")
                    self.assertNotIn("ultra_collect_pending", fake_db.app_settings)

                    fake_db.down = False
                    self.assertTrue(_wait(lambda: "ultra_collect_pending" in fake_db.app_settings))
                    saved = json.loads(fake_db.app_settings["ultra_collect_pending"])
                    self.assertEqual(saved["AA586F312070"]["packets"], 49, "최신 값만 기록돼야 한다")
                finally:
                    writer.shutdown()

    def test_unflushed_setting_is_spooled_on_shutdown(self) -> None:
        fake_db = FakeMariaDBState()
        fake_db.down = True

        def fake_connect(settings: Any, autocommit: bool = False, **_kw: Any) -> FakeConnection:
            raise pymysql.err.OperationalError(2003, "Simulated MariaDB down")

        with tempfile.TemporaryDirectory() as tmp:
            cfg = _make_settings(Path(tmp))
            spool = SpoolStore(cfg.spool_dir)
            with patch("app.db_writer._connect_mariadb", side_effect=fake_connect):
                writer = DbWriter(cfg, spool)
                writer.submit_setting("ultra_collect_pending", {"X": {"packets": 1}})
                writer.shutdown(timeout=3.0)
            ops = [entry["op"] for path in spool.list_pending_files() for _n, entry in spool.iter_records(path)]
            self.assertIn("app_setting", ops)


class TestTxConflictRetry(unittest.TestCase):
    """MariaDB 1020(ER_CHECKREAD) 동시 경합 시 연결을 끊지 않고 트랜잭션 재시도·한도 초과 시 스풀 폴백 검증."""

    def test_error_1020_retries_in_place_without_disconnect_or_spool(self) -> None:
        from unittest.mock import MagicMock

        with tempfile.TemporaryDirectory() as tmp:
            cfg = _make_settings(Path(tmp))
            fake_db = FakeMariaDBState()
            with patch("app.db_writer._connect_mariadb", return_value=FakeConnection(fake_db)):
                writer = DbWriter(cfg, SpoolStore(cfg.spool_dir))
                self.addCleanup(writer.shutdown)
                self.assertTrue(writer.flush(timeout=5.0))

            conn = MagicMock()
            cur_cm = MagicMock()
            cur_cm.__enter__.return_value = MagicMock()
            cur_cm.__exit__.return_value = False
            conn.cursor.return_value = cur_cm
            writer._conn = conn
            writer._ensure_writer_conn = MagicMock(return_value=True)
            calls = {"n": 0}

            def flaky_insert(_cur: Any, _rec: dict[str, Any]) -> bool:
                calls["n"] += 1
                if calls["n"] <= 2:
                    raise pymysql.err.OperationalError(1020, "Record has changed since last read in table 'device'")
                return True

            writer._insert_packet_tx = flaky_insert  # type: ignore[method-assign]
            writer._handle_packet({"mac": "EE0000000001", "sensor_type": "ULTRASONIC"})

            self.assertEqual(calls["n"], 3)
            self.assertEqual(conn.rollback.call_count, 2)
            self.assertEqual(conn.commit.call_count, 1)
            self.assertEqual(conn.close.call_count, 0)
            self.assertIsNotNone(writer._conn)
            self.assertEqual(writer.spool.pending_count(), 0)
            self.assertEqual(writer._packets_saved, 1)
            self.assertEqual(writer._packets_spooled, 0)

    def test_persistent_error_1020_falls_back_to_spool_after_max_retries(self) -> None:
        from unittest.mock import MagicMock

        with tempfile.TemporaryDirectory() as tmp:
            cfg = _make_settings(Path(tmp))
            fake_db = FakeMariaDBState()
            with patch("app.db_writer._connect_mariadb", return_value=FakeConnection(fake_db)):
                writer = DbWriter(cfg, SpoolStore(cfg.spool_dir))
                self.addCleanup(writer.shutdown)
                self.assertTrue(writer.flush(timeout=5.0))

            conn = MagicMock()
            cur_cm = MagicMock()
            cur_cm.__enter__.return_value = MagicMock()
            cur_cm.__exit__.return_value = False
            conn.cursor.return_value = cur_cm
            writer._conn = conn
            writer._ensure_writer_conn = MagicMock(return_value=True)
            calls = {"n": 0}

            def always_conflict(_cur: Any, _rec: dict[str, Any]) -> bool:
                calls["n"] += 1
                raise pymysql.err.OperationalError(1020, "Record has changed since last read in table 'device'")

            writer._insert_packet_tx = always_conflict  # type: ignore[method-assign]
            writer._handle_packet({"mac": "EE0000000001", "sensor_type": "ULTRASONIC"})

            self.assertEqual(calls["n"], 4)
            self.assertEqual(conn.rollback.call_count, 3)
            self.assertEqual(writer.spool.pending_count(), 1)
            self.assertEqual(writer._packets_spooled, 1)


if __name__ == "__main__":
    unittest.main()
