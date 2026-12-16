"""Phase 1 sensor-ingestor 서비스·단일쓰기큐·스풀·CSV왕복·HTTP API 통합 단위 테스트."""

from __future__ import annotations

import json
import socket
import struct
import tempfile
import threading
import time
import unittest
import urllib.error
import urllib.request
from pathlib import Path
from typing import Any
from unittest.mock import MagicMock, patch

import paho.mqtt.client as mqtt
import sys
import types
import uvicorn

try:
    import pymysql
except ModuleNotFoundError:
    # 호스트 Python에 pymysql이 미설치된 환경에서도 모의 DB 단위 테스트를 실행할 수 있게 최소 스텁 제공
    _pymysql = types.ModuleType("pymysql")
    _err = types.ModuleType("pymysql.err")
    _cursors = types.ModuleType("pymysql.cursors")
    _connections = types.ModuleType("pymysql.connections")

    class _MySQLError(Exception):
        pass

    class _OperationalError(_MySQLError):
        pass

    class _InterfaceError(_MySQLError):
        pass

    class _InternalError(_MySQLError):
        pass

    class _DictCursor:
        pass

    class _Connection:
        pass

    _err.MySQLError = _MySQLError
    _err.OperationalError = _OperationalError
    _err.InterfaceError = _InterfaceError
    _err.InternalError = _InternalError
    _cursors.DictCursor = _DictCursor
    _connections.Connection = _Connection
    _pymysql.err = _err
    _pymysql.cursors = _cursors
    _pymysql.connections = _connections
    _pymysql.connect = MagicMock()
    sys.modules["pymysql"] = _pymysql
    sys.modules["pymysql.err"] = _err
    sys.modules["pymysql.cursors"] = _cursors
    sys.modules["pymysql.connections"] = _connections
    import pymysql  # type: ignore[no-redef]

from app.config import Settings
from app.csv_importer import import_folder
from app.csv_writer import CsvWriter
from app.db_writer import DbWriter
from app.ingestor_service import IngestorService
from app.main import create_app
from app.spool import SpoolStore


def _make_ultra_hex(val: float = 1.0) -> str:
    header = bytearray(12)
    header[8] = 25
    header[9] = 200
    body = struct.pack("<320f", *([val] * 320))
    return (bytes(header) + body).hex().upper()


def _make_vibe_hex(n: int = 16) -> str:
    return struct.pack(f">{n}h", *[100 + i for i in range(n)]).hex().upper()


class FakeMariaDBState:
    """MariaDB 11 동작(ON DUPLICATE KEY UPDATE id=id, set_no, app_setting, 장애 주입)을 모사하는 인메모리 DB."""

    def __init__(self) -> None:
        self.down = False
        self.packets: list[dict[str, Any]] = []
        self.dedup_keys: set[str] = set()
        self.devices: dict[str, dict[str, Any]] = {}
        self.sensor_configs: dict[str, dict[str, Any]] = {}
        self.app_settings: dict[str, Any] = {}
        self._next_id = 1
        self._lock = threading.Lock()


class FakeCursor:
    def __init__(self, state: FakeMariaDBState) -> None:
        self.state = state
        self.rowcount = 0
        self.lastrowid = 0
        self._rows: list[dict[str, Any]] = []

    def __enter__(self) -> "FakeCursor":
        return self

    def __exit__(self, *args: Any) -> None:
        pass

    def execute(self, sql: str, params: Any = None) -> int:
        if self.state.down:
            raise pymysql.err.OperationalError(2003, "Simulated MariaDB down")
        s = " ".join(sql.split())
        self._rows = []
        self.rowcount = 0

        with self.state._lock:
            if s.startswith("SELECT @@sql_mode"):
                self._rows = [{"m": "STRICT_TRANS_TABLES,NO_ENGINE_SUBSTITUTION", "tz": "+09:00"}]
            elif s == "SELECT 1":
                self._rows = [{"1": 1}]
            elif s.startswith("SELECT value FROM app_setting"):
                key = params[0]
                if key in self.state.app_settings:
                    self._rows = [{"value": self.state.app_settings[key]}]
            elif s.startswith("INSERT INTO app_setting"):
                self.state.app_settings[params[0]] = params[1]
                self.rowcount = 1
            elif s.startswith("SELECT mac, display_name FROM device"):
                self._rows = []
            elif s.startswith("SELECT set_no, axis, seq FROM packet"):
                mac = params[0]
                matched = [p for p in self.state.packets if p["mac"] == mac and p["sensor_type"] == "ADXL" and p["source"] == ""]
                if matched:
                    last = matched[-1]
                    self._rows = [{"set_no": last["set_no"], "axis": last["axis"], "seq": last["seq"]}]
            elif s.startswith("SELECT set_no FROM packet"):
                mac, stype = params[0], params[1]
                src = "csv" if "source = 'csv'" in s else ""
                matched = [p for p in self.state.packets if p["mac"] == mac and p["sensor_type"] == stype and p["source"] == src]
                if matched:
                    self._rows = [{"set_no": matched[-1]["set_no"]}]
            elif s.startswith("INSERT INTO packet"):
                dedup_key = params[24]
                if dedup_key in self.state.dedup_keys:
                    self.rowcount = 0
                else:
                    self.state.dedup_keys.add(dedup_key)
                    row = {
                        "id": self.state._next_id,
                        "mac": params[0],
                        "received_at": params[1],
                        "sensor_type": params[3],
                        "axis": params[4],
                        "seq": params[5],
                        "tick": params[6],
                        "sample_rate": params[8],
                        "set_key": params[16],
                        "set_no": params[17],
                        "source": params[18],
                        "dedup_key": dedup_key,
                    }
                    self.state._next_id += 1
                    self.state.packets.append(row)
                    self.rowcount = 1
                    self.lastrowid = row["id"]
            elif s.startswith("INSERT INTO device"):
                mac = params[0]
                self.state.devices.setdefault(mac, {"mac": mac})
                self.rowcount = 1
            elif s.startswith("UPDATE device SET kind_view"):
                self.rowcount = 1
            elif s.startswith("SELECT payload FROM sensor_config"):
                mac = params[0]
                if mac in self.state.sensor_configs:
                    self._rows = [{"payload": self.state.sensor_configs[mac]["payload"]}]
            elif s.startswith("INSERT INTO sensor_config"):
                self.state.sensor_configs[params[0]] = {"action": params[1], "payload": params[2]}
                self.rowcount = 1
        return self.rowcount

    def fetchone(self) -> dict[str, Any] | None:
        return self._rows[0] if self._rows else None

    def fetchall(self) -> list[dict[str, Any]]:
        return list(self._rows)


class FakeConnection:
    def __init__(self, state: FakeMariaDBState) -> None:
        self.state = state

    def cursor(self) -> FakeCursor:
        if self.state.down:
            raise pymysql.err.OperationalError(2003, "Simulated MariaDB down")
        return FakeCursor(self.state)

    def ping(self, reconnect: bool = False) -> None:
        if self.state.down:
            raise pymysql.err.OperationalError(2003, "Simulated MariaDB down")

    def commit(self) -> None:
        if self.state.down:
            raise pymysql.err.OperationalError(2003, "Simulated MariaDB down")

    def rollback(self) -> None:
        pass

    def close(self) -> None:
        pass


def _make_settings(tmp_dir: Path) -> Settings:
    return Settings(
        db_host="127.0.0.1",
        db_port=3306,
        db_name="sensor_platform",
        db_user="sensor_app",
        db_password="pw",
        internal_token="test-secret-token",
        csv_dir=tmp_dir / "csv",
        spool_dir=tmp_dir / "spool",
        dedup_bucket_mode="day",
        spool_replay_interval_s=0.1,
        puback_deadline_s=5.0,
        auto_connect_enabled=False,
        db_queue_maxsize=1000,
    )


class TestDbWriterSpoolAndCsvRoundTrip(unittest.TestCase):
    def test_db_outage_spool_replay_zero_loss_zero_dup(self) -> None:
        fake_db = FakeMariaDBState()

        def fake_connect(settings: Settings, autocommit: bool = False, **_kw: Any) -> FakeConnection:
            if fake_db.down:
                raise pymysql.err.OperationalError(2003, "Simulated MariaDB down")
            return FakeConnection(fake_db)

        with tempfile.TemporaryDirectory() as tmp:
            cfg = _make_settings(Path(tmp))
            spool = SpoolStore(cfg.spool_dir)
            with patch("app.db_writer._connect_mariadb", side_effect=fake_connect):
                writer = DbWriter(cfg, spool)
                try:
                    self.assertTrue(writer.flush(timeout=5.0))
                    self.assertTrue(writer.is_db_ok())

                    # 1) DB 장애 주입: 15건 제출 -> 스풀에 저장되어야 함
                    fake_db.down = True
                    ultra_hex = _make_ultra_hex(0.5)
                    for i in range(15):
                        writer.submit_packet({
                            "device": "aa586f312070",
                            "kind": "ULTRASONIC",
                            "axis": "H",
                            "seq": f"{i:02X}",
                            "tick": str(1000 + i),
                            "sensor_data": ultra_hex,
                            "received_at": f"2026-12-14 18:00:{i:02d}.123",
                        })
                    # 스풀 파일 생성 대기
                    deadline = time.monotonic() + 5.0
                    while time.monotonic() < deadline and spool.pending_count() == 0:
                        time.sleep(0.05)
                    self.assertGreater(spool.pending_count(), 0)
                    self.assertEqual(len(fake_db.packets), 0)

                    # 2) DB 복구 -> 자동 재적재 + 중복 1건 재제출
                    fake_db.down = False
                    writer.submit_packet({
                        "device": "AA586F312070",
                        "kind": "ULTRASONIC",
                        "axis": "H",
                        "seq": "00",
                        "tick": "1000",
                        "sensor_data": ultra_hex,
                        "received_at": "2026-12-14 18:00:00.123",
                    })
                    self.assertTrue(writer.flush(timeout=5.0))
                    self.assertEqual(spool.pending_count(), 0)
                    self.assertEqual(len(fake_db.packets), 15)
                    self.assertEqual(writer.stats()["packets_duplicates"], 1)
                    self.assertEqual(fake_db.packets[0]["mac"], "AA586F312070")
                finally:
                    writer.shutdown()

    def test_csv_writer_and_reimport_zero_duplicates(self) -> None:
        fake_db = FakeMariaDBState()

        def fake_connect(settings: Settings, autocommit: bool = False, **_kw: Any) -> FakeConnection:
            return FakeConnection(fake_db)

        with tempfile.TemporaryDirectory() as tmp:
            cfg = _make_settings(Path(tmp))
            spool = SpoolStore(cfg.spool_dir)
            csv_writer = CsvWriter(cfg.csv_dir)
            with patch("app.db_writer._connect_mariadb", side_effect=fake_connect):
                db_writer = DbWriter(cfg, spool)
                service = IngestorService(cfg, db_writer, csv_writer)
                try:
                    csv_writer.start_session()
                    ultra_hex = _make_ultra_hex(1.0)
                    vibe_hex = _make_vibe_hex(16)
                    # 초음파 1건 + ADXL 3축 세트 1세트
                    service._handle_json_message("D/TESTMAC01", {
                        "dvicMacAddr": "testmac01", "seq": "01", "tick": "501", "sensorData": ultra_hex,
                    })
                    for seq_h in ("1A", "2B", "3C"):
                        service._handle_json_message("V/TESTMAC02", {
                            "dvicMacAddr": "TESTMAC02", "seq": seq_h, "tick": "601",
                            "samplerate": "0x0F", "numofsample": 16, "acqStatus": "OK", "sensorData": vibe_hex,
                        })
                    # 프로토콜 오류 진동 패킷 (HEX CSV만 저장, DB·그래프 제외)
                    service._handle_json_message("V/TESTMAC02", {
                        "dvicMacAddr": "TESTMAC02", "seq": "1D", "tick": "602",
                        "samplerate": "0x0F", "numofsample": 16, "acqStatus": "ACQ_TIMEOUT", "sensorData": vibe_hex,
                    })

                    db_writer.flush(timeout=5.0)
                    csv_writer.queue.join()

                    # DB에는 정상 4건만 들어가고, ADXL 3축은 같은 set_no(1)
                    self.assertEqual(len(fake_db.packets), 4)
                    adxl_rows = [p for p in fake_db.packets if p["mac"] == "TESTMAC02"]
                    self.assertEqual({r["set_no"] for r in adxl_rows}, {1})
                    self.assertEqual({r["sample_rate"] for r in adxl_rows}, {15})

                    # Phase D4: 초음파 실시간 state에 원시 sensor_data_hex가 포함되어야 함(dB 환산은 Spring Java DSP가 수행)
                    st_u = service.state("TESTMAC01")
                    self.assertTrue(len(st_u["latest_ultrasonic"]["sensor_data_hex"]) > 100)
                    st_v = service.state("TESTMAC02")
                    self.assertEqual(len(st_v["latest_frame"]["frames"]), 3)

                    # CSV 재가져오기 실행 -> 정상 4건은 중복 차단(saved=0, duplicates=4), 오류 1건은 skipped=1
                    imp_res = import_folder(db_writer, cfg.csv_dir)
                    self.assertEqual(imp_res["saved"], 0)
                    self.assertEqual(imp_res["duplicates"], 4)
                    self.assertEqual(imp_res["skipped"], 1)
                finally:
                    csv_writer.shutdown()
                    db_writer.shutdown()


class TestMode1AutoClearAndHttpApi(unittest.TestCase):
    def test_mode1_two_packet_auto_clear(self) -> None:
        fake_db = FakeMariaDBState()
        with tempfile.TemporaryDirectory() as tmp:
            cfg = _make_settings(Path(tmp))
            spool = SpoolStore(cfg.spool_dir)
            csv_writer = CsvWriter(cfg.csv_dir)
            with patch("app.db_writer._connect_mariadb", return_value=FakeConnection(fake_db)):
                db_writer = DbWriter(cfg, spool)
                service = IngestorService(cfg, db_writer, csv_writer)
                try:
                    mock_client = MagicMock()
                    pub_calls: list[tuple[str, bytes, bool]] = []

                    def fake_pub(topic, body, qos=1, retain=True):
                        pub_calls.append((topic, body, retain))
                        info = MagicMock()
                        info.rc = mqtt.MQTT_ERR_SUCCESS
                        info.is_published.return_value = True
                        return info

                    mock_client.publish.side_effect = fake_pub
                    service.client = mock_client
                    service.connected = True

                    # MODE 1 명령 전송
                    res = service.execute_command({
                        "action": "apply",
                        "macs": ["ULTRAMAC01"],
                        "sensorType": "ULTRASONIC",
                        "ultra_mode": "1",
                        "ultra_commpath": "0",
                        "ultra_period": "0",
                    })
                    self.assertTrue(res["ok"])
                    self.assertIn("ULTRAMAC01", service.collect_pending())

                    # 초음파 데이터 2건 수신 -> 자동 retain 삭제(빈 메시지 publish)
                    ultra_hex = _make_ultra_hex(0.8)
                    service._handle_json_message("D/ULTRAMAC01", {"dvicMacAddr": "ULTRAMAC01", "seq": "01", "tick": "10", "sensorData": ultra_hex})
                    self.assertIn("ULTRAMAC01", service.collect_pending())
                    service._handle_json_message("D/ULTRAMAC01", {"dvicMacAddr": "ULTRAMAC01", "seq": "02", "tick": "11", "sensorData": ultra_hex})

                    deadline = time.monotonic() + 3.0
                    while time.monotonic() < deadline and "ULTRAMAC01" in service.collect_pending():
                        time.sleep(0.05)
                    self.assertNotIn("ULTRAMAC01", service.collect_pending())
                    self.assertTrue(any(t == "S/ULTRAMAC01" and b == b"" and r is True for t, b, r in pub_calls))
                    self.assertEqual(service.retain_state["ULTRAMAC01"]["state"], "deleted")
                finally:
                    csv_writer.shutdown()
                    db_writer.shutdown()

    def test_fastapi_endpoints_and_token_auth(self) -> None:
        fake_db = FakeMariaDBState()
        with tempfile.TemporaryDirectory() as tmp:
            cfg = _make_settings(Path(tmp))
            with patch("app.db_writer._connect_mariadb", return_value=FakeConnection(fake_db)):
                app = create_app(cfg)
                # 빈 포트 확보
                sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
                sock.bind(("127.0.0.1", 0))
                port = sock.getsockname()[1]
                sock.close()

                server = uvicorn.Server(uvicorn.Config(app, host="127.0.0.1", port=port, log_level="error"))
                thread = threading.Thread(target=server.run, daemon=True)
                thread.start()
                try:
                    base = f"http://127.0.0.1:{port}"
                    deadline = time.monotonic() + 5.0
                    while time.monotonic() < deadline:
                        try:
                            with urllib.request.urlopen(f"{base}/health/live", timeout=1) as r:
                                if r.status == 200:
                                    break
                        except Exception:
                            time.sleep(0.05)

                    # 1) /health/live & /health/ready
                    with urllib.request.urlopen(f"{base}/health/ready", timeout=2) as r:
                        ready = json.loads(r.read().decode("utf-8"))
                        self.assertEqual(r.status, 200)
                        self.assertTrue(ready["ok"])
                        self.assertTrue(ready["db_ok"])

                    # 2) 토큰 없이 /internal/ingestor/state -> 401
                    with self.assertRaises(urllib.error.HTTPError) as ctx:
                        urllib.request.urlopen(f"{base}/internal/ingestor/state", timeout=2)
                    self.assertEqual(ctx.exception.code, 401)

                    # 3) 올바른 토큰으로 /internal/ingestor/state -> 200
                    req = urllib.request.Request(
                        f"{base}/internal/ingestor/state",
                        headers={"X-Internal-Token": cfg.internal_token},
                    )
                    with urllib.request.urlopen(req, timeout=2) as r:
                        st = json.loads(r.read().decode("utf-8"))
                        self.assertEqual(r.status, 200)
                        self.assertIn("logs", st)
                        self.assertIn("profiles", st)

                    # 4) /internal/ingestor/command/preview
                    req_prev = urllib.request.Request(
                        f"{base}/internal/ingestor/command/preview",
                        data=json.dumps({
                            "sensorType": "ULTRASONIC", "ultra_mode": "0", "ultra_period": "600",
                        }).encode("utf-8"),
                        headers={"X-Internal-Token": cfg.internal_token, "Content-Type": "application/json"},
                        method="POST",
                    )
                    with urllib.request.urlopen(req_prev, timeout=2) as r:
                        prev = json.loads(r.read().decode("utf-8"))
                        self.assertEqual(prev["payload"], {"MODE": 0, "SENSING_PERIOD": "600"})
                finally:
                    server.should_exit = True
                    thread.join(timeout=5.0)


if __name__ == "__main__":
    unittest.main(verbosity=2)
