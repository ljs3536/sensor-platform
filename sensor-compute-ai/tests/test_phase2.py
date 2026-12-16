"""Phase 2 sensor-compute-ai 단위·서비스·API 통합 테스트."""

from __future__ import annotations

import json
import socket
import struct
import sys
import tempfile
import threading
import time
import types
import unittest
import urllib.error
import urllib.request
from datetime import datetime
from pathlib import Path
from typing import Any
from unittest.mock import MagicMock

import numpy as np
import uvicorn

try:
    import pymysql  # noqa: F401
except ModuleNotFoundError:
    _pymysql = types.ModuleType("pymysql")
    _err = types.ModuleType("pymysql.err")
    _cursors = types.ModuleType("pymysql.cursors")
    _connections = types.ModuleType("pymysql.connections")
    _cursors.DictCursor = object
    _connections.Connection = object
    _pymysql.err = _err
    _pymysql.cursors = _cursors
    _pymysql.connections = _connections
    _pymysql.connect = MagicMock()
    sys.modules["pymysql"] = _pymysql
    sys.modules["pymysql.err"] = _err
    sys.modules["pymysql.cursors"] = _cursors
    sys.modules["pymysql.connections"] = _connections

from app import limits, ultrasonic_db
from app.ai.ai_service import AiService
from app.config import Settings
from app.main import create_app
from app.storage import LocalModelStorage
from app.vibration_service import (
    compute_adxl_set_stats,
    compute_piezo_packet_stats,
    compute_vibration_from_frames,
    default_stat_profile_settings,
)
from app.workers.auto_infer_worker import AutoInferWorker
from app.workers.retention_worker import RetentionWorker
from app.workers.site_watch_worker import AlertNotifier, evaluate_sensor_state
from app.workers.stats_worker import (
    aggregate_ultrasonic_hour_bucket,
    aggregate_vibration_hour_bucket,
)


def _make_sine_int16_hex(fs: float = 3200.0, n: int = 1024, freq_hz: float = 100.0, amp: float = 1000.0) -> str:
    t = np.arange(n, dtype=np.float64) / fs
    y = np.rint(amp * np.sin(2.0 * np.pi * freq_hz * t)).astype(">i2")
    return y.tobytes().hex().upper()


def _make_ultra_hex(val: float = 0.5, peak_bin: int = 100, peak_val: float = 2.0) -> str:
    header = bytearray(12)
    header[8] = 25
    header[9] = 200
    arr = [val] * 320
    arr[peak_bin] = peak_val
    return (bytes(header) + struct.pack("<320f", *arr)).hex().upper()


class FakeDatabase:
    """MariaDB 11 Database 인터페이스를 모사하는 인메모리 테스트 더블."""

    def __init__(self) -> None:
        self.settings_map: dict[str, Any] = {
            "auto_infer": {"enabled": True},
            "retention_days": {"days": 180},
        }
        self.packets: dict[int, dict[str, Any]] = {}
        self.devices: dict[str, dict[str, Any]] = {}
        self.models: dict[int, dict[str, Any]] = {
            1: {
                "id": 1,
                "name": "기본 모델 (default)",
                "mac": "*",
                "sensor_type": "ULTRASONIC",
                "model_type": "CNN",
                "file_key": "default",
                "params": "{}",
                "threshold": 0.01,
                "status": "ready",
            }
        }
        self.ai_infers: list[dict[str, Any]] = []
        self.cursors: dict[str, int] = {"auto_infer": 0}
        self.deleted_batches: list[tuple[int, int]] = []
        self._next_infer_id = 1
        self._lock = threading.Lock()
        self.beats = {}

    def ping(self) -> bool:
        return True

    # worker_heartbeat / 이름 잠금 (프로세스 간 잠금은 공유 dict로 모사)
    beats: dict[str, dict[str, Any]] = {}

    def beat(self, name: str, interval_s: float, status: str = "ok", detail: Any = None, host: str = "") -> None:
        self.beats[name] = {"name": name, "interval_s": interval_s, "status": status, "detail": detail, "host": host, "age_s": 0}

    def get_beat(self, name: str) -> dict[str, Any] | None:
        return self.beats.get(name)

    _named_locks: dict[str, int] = {}

    def try_named_lock(self, name: str, timeout_s: float = 0.0) -> bool:
        me = threading.get_ident()
        deadline = time.monotonic() + timeout_s
        while True:
            with self._lock:
                holder = self._named_locks.get(name)
                if holder is None or holder == me:
                    self._named_locks[name] = me
                    return True
            if time.monotonic() >= deadline:
                return False
            time.sleep(0.01)

    def release_named_lock(self, name: str) -> None:
        with self._lock:
            if self._named_locks.get(name) == threading.get_ident():
                self._named_locks.pop(name, None)

    def named_lock_in_use(self, name: str) -> bool:
        return name in self._named_locks

    def close_thread_conn(self) -> None:
        return None

    def get_setting(self, key: str, default: Any = None) -> Any:
        return self.settings_map.get(key, default)

    def save_setting(self, key: str, value: Any) -> None:
        self.settings_map[key] = value

    def fetch_packets_by_ids(self, packet_ids: list[int]) -> list[dict[str, Any]]:
        return [self.packets[pid] for pid in packet_ids if pid in self.packets]

    def fetch_packet_by_id(self, packet_id: int) -> dict[str, Any] | None:
        return self.packets.get(int(packet_id))

    def get_srss_limit_row(self, mac: str) -> dict[str, Any] | None:
        return None

    def get_cursor(self, cursor_key: str) -> int:
        return int(self.cursors.get(cursor_key, 0))

    def set_cursor(self, cursor_key: str, through_id: int) -> None:
        self.cursors[cursor_key] = max(self.cursors.get(cursor_key, 0), int(through_id))

    def get_ai_model(self, model_id: int) -> dict[str, Any] | None:
        return self.models.get(int(model_id))

    def get_default_ai_model(self) -> dict[str, Any] | None:
        for m in self.models.values():
            if m["file_key"] == "default":
                return m
        return None

    def list_all_model_file_keys(self) -> list[str]:
        return [m["file_key"] for m in self.models.values()]

    def fail_orphan_training_models(self) -> list[dict[str, Any]]:
        out = []
        for m in self.models.values():
            if m["status"] == "training":
                m["status"] = "failed"
                m["error"] = "서버 재시작으로 학습이 중단됨"
                out.append(dict(m))
        return out

    def mark_ai_model_ready(self, model_id: int, **kwargs: Any) -> None:
        with self._lock:
            m = self.models[int(model_id)]
            if m["status"] == "training":
                m.update(kwargs)
                m["status"] = "ready"
                m["error"] = ""

    def mark_ai_model_failed(self, model_id: int, error: str, train_seconds: float | None = None) -> None:
        with self._lock:
            m = self.models[int(model_id)]
            if m["status"] == "training":
                m["status"] = "failed"
                m["error"] = error
                if train_seconds is not None:
                    m["train_seconds"] = train_seconds

    def mark_ai_model_canceled(self, model_id: int, reason: str = "취소") -> None:
        with self._lock:
            m = self.models.get(int(model_id))
            if m and m["status"] == "training":
                m["status"] = "canceled"
                m["error"] = reason

    def insert_ai_infer(self, **kwargs: Any) -> int:
        with self._lock:
            iid = self._next_infer_id
            self._next_infer_id += 1
            rec = dict(kwargs, id=iid)
            self.ai_infers.append(rec)
            if kwargs.get("source") == "auto" and kwargs.get("mac") in self.devices:
                self.devices[kwargs["mac"]]["last_auto_infer_id"] = iid
            return iid

    def get_device_for_auto_infer(self, mac: str) -> dict[str, Any] | None:
        return self.devices.get(mac)

    def fetch_stable_packets_after(
        self, cursor_id: int, stable_window_s: int, limit: int = 20, sensor_types=None
    ) -> list[dict[str, Any]]:
        rows = [p for pid, p in sorted(self.packets.items()) if pid > cursor_id]
        if sensor_types:
            rows = [p for p in rows if p["sensor_type"] in sensor_types]
        return rows[:limit]

    def delete_expired_packets_batch(self, retention_days: int, limit: int = 1000) -> int:
        self.deleted_batches.append((retention_days, limit))
        return 0

    def get_stat_meta(self, table: str, key: str) -> dict[str, Any] | None:
        return None


def _make_settings(tmp: Path, role: str = "all") -> Settings:
    seed_dir = Path(__file__).resolve().parents[1] / "default_model"
    return Settings(
        compute_role=role,
        db_host="127.0.0.1",
        db_port=3306,
        db_name="sensor_platform",
        db_user="u",
        db_password="p",
        internal_token="p2-secret-token",
        ingestor_url="http://127.0.0.1:18100",
        model_dir=tmp / "models",
        default_model_seed_dir=seed_dir,
        infer_workers=1,
        train_workers=1,
        infer_timeout_s=15.0,
        train_timeout_s=60.0,
        stable_window_s=3,
        auto_infer_poll_s=0.1,
        auto_infer_batch_size=10,
        auto_infer_rate_limit_hz=50.0,
        stats_poll_s=60.0,
        site_watch_interval_s=60.0,
        retention_run_hour=3,
        retention_batch_size=1000,
        alert_webhook_url="",
        use_mock_ai=True,
    )


class TestSignalAndStats(unittest.TestCase):
    def test_vibration_frame_fft_psd_and_ifft(self) -> None:
        hx = _make_sine_int16_hex(3200.0, 1024, 100.0, 800.0)
        frames = [
            {"axis": "X", "sampleRateCode": "0x0F", "sampleCount": 1024, "sensorDataHex": hx},
            {"axis": "Y", "sampleRateCode": "0x0F", "sampleCount": 1024, "sensorDataHex": hx},
            {"axis": "Z", "sampleRateCode": "0x0F", "sampleCount": 1024, "sensorDataHex": hx},
        ]
        # FFT 모드
        res_fft = compute_vibration_from_frames("ADXL", frames, {"adxl": {"fft_unit": "mm/s RMS"}})
        self.assertEqual(res_fft["sensorType"], "ADXL")
        self.assertTrue(res_fft["srss"]["ok"])
        self.assertGreater(res_fft["srss"]["level"], 0.0)
        self.assertEqual(set(res_fft["series"].keys()), {"X", "Y", "Z"})

        # PSD 모드
        res_psd = compute_vibration_from_frames("ADXL", frames, {"psd": {"on": True}, "adxl": {"fft_unit": "mm/s RMS"}})
        self.assertTrue(res_psd["psd"]["on"])
        self.assertGreater(res_psd["psd"]["level"], 0.0)

        # IFFT 검증
        res_chk = compute_vibration_from_frames("ADXL", frames, mode="fft_check", device="TESTMAC")
        self.assertTrue(res_chk["ok"])
        self.assertTrue(res_chk["passed"])
        self.assertEqual(len(res_chk["axes"]), 3)

        # PIEZO 통계 및 ADXL 세트 통계
        prof = default_stat_profile_settings()
        adxl_st = compute_adxl_set_stats(
            {
                a: {"sensor_data_hex": hx, "sample_rate": 15, "sample_count": 1024}
                for a in ("X", "Y", "Z")
            },
            prof,
        )
        self.assertGreater(adxl_st["srss_mms"], 0.0)
        self.assertEqual(adxl_st["sample_rate"], 3200)

        piezo_hx = _make_sine_int16_hex(25600.0, 1024, 200.0, 500.0)
        piezo_st = compute_piezo_packet_stats(
            {"sensor_data_hex": piezo_hx, "sample_rate": 25600, "sample_count": 1024, "acq_status": "OK"},
            prof,
        )
        self.assertGreater(piezo_st["srss_mms"], 0.0)
        self.assertIsNone(piezo_st["x_mms"])

    def test_full_bucket_recompute_ultrasonic_and_vibration(self) -> None:
        cfg = ultrasonic_db.default_config()
        p1 = {"id": 1, "mac": "M1", "received_at": "2026-12-15 10:05:00.000", "sensor_data_hex": _make_ultra_hex(0.5, 100, 1.0)}
        p2 = {"id": 2, "mac": "M1", "received_at": "2026-12-15 10:25:00.000", "sensor_data_hex": _make_ultra_hex(0.5, 100, 3.0)}
        # 늦게 도착한 과거 시각 패킷 (id=50, received_at=10:15)
        p_late = {"id": 50, "mac": "M1", "received_at": "2026-12-15 10:15:00.000", "sensor_data_hex": _make_ultra_hex(0.5, 100, 5.0)}

        agg_all = aggregate_ultrasonic_hour_bucket("M1", "2026-12-15 10:00:00.000", [p1, p2, p_late], cfg)
        assert agg_all is not None
        self.assertEqual(agg_all["packet_count"], 3)
        self.assertEqual(agg_all["first_id"], 1)
        self.assertEqual(agg_all["through_id"], 50)
        self.assertEqual(sum(json.loads(agg_all["peak_hist"]).values()), 3)

        # 진동 버킷 전체 재계산 (live 세트 + late csv 세트)
        hx = _make_sine_int16_hex(3200.0, 512, 100.0, 600.0)
        prof = default_stat_profile_settings()
        v_rows = [
            {"id": 1, "mac": "V1", "received_at": "2026-12-15 10:01:00.000", "sensor_type": "ADXL", "axis": "X", "seq": "1A", "sample_rate": 15, "sample_count": 512, "sensor_data_hex": hx, "source": ""},
            {"id": 2, "mac": "V1", "received_at": "2026-12-15 10:01:01.000", "sensor_type": "ADXL", "axis": "Y", "seq": "2B", "sample_rate": 15, "sample_count": 512, "sensor_data_hex": hx, "source": ""},
            {"id": 3, "mac": "V1", "received_at": "2026-12-15 10:01:02.000", "sensor_type": "ADXL", "axis": "Z", "seq": "3C", "sample_rate": 15, "sample_count": 512, "sensor_data_hex": hx, "source": ""},
            {"id": 90, "mac": "V1", "received_at": "2026-12-15 10:00:10.000", "sensor_type": "ADXL", "axis": "X", "seq": "11", "sample_rate": 15, "sample_count": 512, "sensor_data_hex": hx, "source": "csv"},
            {"id": 91, "mac": "V1", "received_at": "2026-12-15 10:00:11.000", "sensor_type": "ADXL", "axis": "Y", "seq": "22", "sample_rate": 15, "sample_count": 512, "sensor_data_hex": hx, "source": "csv"},
            {"id": 92, "mac": "V1", "received_at": "2026-12-15 10:00:12.000", "sensor_type": "ADXL", "axis": "Z", "seq": "33", "sample_rate": 15, "sample_count": 512, "sensor_data_hex": hx, "source": "csv"},
        ]
        v_agg = aggregate_vibration_hour_bucket(1, "V1", "ADXL", "2026-12-15 10:00:00.000", v_rows, prof)
        assert v_agg is not None
        self.assertEqual(v_agg["set_count"], 2)
        self.assertEqual(v_agg["first_id"], 1)
        self.assertEqual(v_agg["through_id"], 92)


class TestStorageSiteWatchRetention(unittest.TestCase):
    def test_storage_seed_delete_and_orphan_cleanup(self) -> None:
        seed_dir = Path(__file__).resolve().parents[1] / "default_model"
        with tempfile.TemporaryDirectory() as tmp:
            storage = LocalModelStorage(Path(tmp) / "models", seed_dir=seed_dir)
            storage.seed_default_model()
            self.assertTrue(storage.file_status("default")["file_ok"])

            # 고아 파일 + 임시 파일 생성
            (storage.local_dir() / "m_orphan1.ckpt").write_bytes(b"x")
            (storage.local_dir() / "m_orphan1_prototype.npy").write_bytes(b"y")
            (storage.local_dir() / ".m_orphan1.ckpt.123.tmp").write_bytes(b"z")
            (storage.local_dir() / "m_valid1.ckpt").write_bytes(b"a")
            (storage.local_dir() / "m_valid1_prototype.npy").write_bytes(b"b")

            removed = storage.cleanup_orphans(["default", "m_valid1"])
            self.assertEqual(len(removed), 3)
            self.assertTrue(storage.file_status("default")["file_ok"])
            self.assertTrue(storage.file_status("m_valid1")["file_ok"])

            # 기본 모델 삭제는 거부
            with self.assertRaises(ValueError):
                storage.delete_model_files("default")
            # 커스텀 모델 삭제
            del_removed = storage.delete_model_files("m_valid1")
            self.assertEqual(len(del_removed), 2)
            self.assertFalse(storage.file_status("m_valid1")["file_ok"])

    def test_site_watch_vibration_and_ultrasonic_states(self) -> None:
        now = datetime(2026, 12, 15, 10, 0, 0)
        # 진동 위험(>= 4.5 mm/s)
        v_res = evaluate_sensor_state(
            {
                "mac": "V1", "display_name": "펌프1", "last_sensor": "ADXL",
                "last_at": "2026-12-15 09:59:30.000",
                "config_payload": json.dumps({"SENSING_PERIOD": "60"}),
                "limit_mm_s": 4.5, "vibe_srss_mms": 5.2, "recent_times": [],
            },
            True,
            now,
        )
        self.assertEqual(v_res["state"], "alarm")
        self.assertEqual(v_res["alarm"], "over")

        # 초음파 정상 수신 + AI 정상 -> good
        u_good = evaluate_sensor_state(
            {
                "mac": "U1", "display_name": "배관1", "last_sensor": "ULTRASONIC",
                "last_at": "2026-12-15 09:59:20.000",
                "config_payload": json.dumps({"MODE": 0, "SENSING_PERIOD": "60"}),
                "ai_score": 0.003, "ai_anomaly": False, "recent_times": [],
            },
            True,
            now,
        )
        self.assertEqual(u_good["state"], "good")

        # 초음파 미수신 -> lost
        u_lost = evaluate_sensor_state(
            {
                "mac": "U2", "display_name": "배관2", "last_sensor": "ULTRASONIC",
                "last_at": "2026-12-15 09:50:00.000",
                "config_payload": json.dumps({"MODE": 0, "SENSING_PERIOD": "60"}),
                "ai_score": 0.003, "ai_anomaly": False, "recent_times": [],
            },
            True,
            now,
        )
        self.assertEqual(u_lost["state"], "lost")

    def test_retention_worker_respects_zero_and_days(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            db = FakeDatabase()
            cfg = _make_settings(Path(tmp))
            worker = RetentionWorker(cfg, db)  # type: ignore[arg-type]

            db.save_setting("retention_days", {"days": 0})
            r0 = worker.run_once()
            self.assertTrue(r0["skipped"])
            self.assertEqual(db.deleted_batches, [])

            db.save_setting("retention_days", {"days": 90})
            r1 = worker.run_once()
            self.assertFalse(r1["skipped"])
            self.assertEqual(db.deleted_batches, [(90, 1000)])


class TestAiAutoInferAndHttpApi(unittest.TestCase):
    def test_auto_infer_worker_and_orphan_cleanup(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            db = FakeDatabase()
            db.models[99] = {
                "id": 99, "name": "고아학습", "mac": "U1", "file_key": "m_deadbeef",
                "params": "{}", "threshold": None, "status": "training",
            }
            db.devices["U1"] = {"mac": "U1", "display_name": "초음파1", "auto_infer_enabled": True, "active_model_id": None}
            db.packets[10] = {"id": 10, "mac": "U1", "sensor_type": "ULTRASONIC", "sensor_data_hex": _make_ultra_hex(0.5)}
            db.packets[11] = {"id": 11, "mac": "U1", "sensor_type": "ULTRASONIC", "sensor_data_hex": _make_ultra_hex(1.0)}

            cfg = _make_settings(Path(tmp), role="worker")
            storage = LocalModelStorage(cfg.model_dir, seed_dir=cfg.default_model_seed_dir)
            ai = AiService(cfg, db, storage)  # type: ignore[arg-type]
            try:
                cleanup = ai.startup_cleanup()
                self.assertEqual(cleanup["orphan_training_count"], 1)
                self.assertEqual(db.models[99]["status"], "failed")

                worker = AutoInferWorker(cfg, db, ai)  # type: ignore[arg-type]
                res = worker.run_once()
                self.assertEqual(res["inferred"], 2)
                self.assertEqual(db.get_cursor("auto_infer"), 11)
                self.assertEqual(len(db.ai_infers), 2)
                self.assertEqual(db.devices["U1"]["last_auto_infer_id"], 2)
            finally:
                ai.shutdown()

    def test_fastapi_internal_endpoints_train_infer_delete(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            db = FakeDatabase()
            db.devices["U1"] = {"mac": "U1", "display_name": "초음파1", "auto_infer_enabled": True, "active_model_id": None}
            for pid in range(1, 8):
                db.packets[pid] = {
                    "id": pid, "mac": "U1", "received_at": f"2026-12-15 10:0{pid}:00.000",
                    "sensor_type": "ULTRASONIC", "sensor_data_hex": _make_ultra_hex(0.5 + pid * 0.01),
                }
            cfg = _make_settings(Path(tmp), role="api")
            app = create_app(cfg, db=db)  # type: ignore[arg-type]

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

                # /health/ready
                with urllib.request.urlopen(f"{base}/health/ready", timeout=2) as r:
                    ready = json.loads(r.read().decode("utf-8"))
                    self.assertEqual(r.status, 200)
                    self.assertTrue(ready["ok"])
                    self.assertEqual(ready["role"], "api")

                # 토큰 없이 401
                with self.assertRaises(urllib.error.HTTPError) as ctx:
                    urllib.request.urlopen(
                        urllib.request.Request(f"{base}/internal/compute/ultrasonic", data=b'{"packetIds":[1]}', headers={"Content-Type": "application/json"}, method="POST"),
                        timeout=2,
                    )
                self.assertEqual(ctx.exception.code, 401)

                headers = {"X-Internal-Token": cfg.internal_token, "Content-Type": "application/json"}

                # 1) /internal/compute/ultrasonic
                req = urllib.request.Request(f"{base}/internal/compute/ultrasonic", data=json.dumps({"packetIds": [1, 2]}).encode(), headers=headers, method="POST")
                with urllib.request.urlopen(req, timeout=3) as r:
                    ures = json.loads(r.read().decode("utf-8"))
                    self.assertEqual(len(ures["items"]), 2)
                    self.assertEqual(len(ures["items"][0]["dbSpl"]), 320)

                # 2) /internal/ai/infer (수동 추론 -> ai_infer 직접 INSERT)
                req = urllib.request.Request(
                    f"{base}/internal/ai/infer",
                    data=json.dumps({"modelId": 1, "packetId": 1, "createdBy": 7}).encode(),
                    headers=headers,
                    method="POST",
                )
                with urllib.request.urlopen(req, timeout=5) as r:
                    ires = json.loads(r.read().decode("utf-8"))
                    self.assertTrue(ires["ok"])
                    self.assertEqual(ires["inferId"], 1)
                    self.assertEqual(db.ai_infers[0]["source"], "manual")
                    self.assertEqual(db.ai_infers[0]["created_by"], 7)

                # 3) /internal/ai/train (202 Accepted -> 비동기 완료 후 ai_model='ready')
                # Spring은 training 행을 만든 직후 학습을 요청한다(기동 전부터 있던 training 행은 고아로 정리되므로 여기서 만든다).
                db.models[2] = {
                    "id": 2, "name": "전용모델1", "mac": "U1", "file_key": "m_0123456789abcdef0123456789abcdef",
                    "params": '{"epochs": 2}', "threshold": None, "status": "training",
                }
                req = urllib.request.Request(
                    f"{base}/internal/ai/train",
                    data=json.dumps({"modelId": 2, "packetIds": [1, 2, 3, 4, 5, 6, 7]}).encode(),
                    headers=headers,
                    method="POST",
                )
                with urllib.request.urlopen(req, timeout=5) as r:
                    self.assertEqual(r.status, 202)
                    tres = json.loads(r.read().decode("utf-8"))
                    self.assertTrue(tres["accepted"])

                deadline = time.monotonic() + 5.0
                while time.monotonic() < deadline and db.models[2]["status"] == "training":
                    time.sleep(0.05)
                self.assertEqual(db.models[2]["status"], "ready")
                self.assertGreater(db.models[2]["threshold"], 0.0)

                # 4) DELETE /internal/ai/models/{fileKey}
                fk = db.models[2]["file_key"]
                req = urllib.request.Request(f"{base}/internal/ai/models/{fk}", headers=headers, method="DELETE")
                with urllib.request.urlopen(req, timeout=3) as r:
                    dres = json.loads(r.read().decode("utf-8"))
                    self.assertTrue(dres["ok"])
                    self.assertEqual(len(dres["removed"]), 2)
            finally:
                server.should_exit = True
                thread.join(timeout=5.0)


if __name__ == "__main__":
    unittest.main(verbosity=2)
