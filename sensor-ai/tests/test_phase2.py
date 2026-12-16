"""Phase D4 순수 AI 엔진(`sensor-ai`, DB 미접근) 단위·HTTP API 테스트."""

from __future__ import annotations

import json
import socket
import tempfile
import threading
import time
import unittest
import urllib.error
import urllib.request
from pathlib import Path

import uvicorn

from app.config import Settings
from app.main import create_app
from app.storage import LocalModelStorage


def _make_settings(model_dir: Path, seed_dir: Path) -> Settings:
    return Settings(
        internal_token="test-token",
        model_dir=model_dir,
        default_model_seed_dir=seed_dir,
        infer_workers=1,
        train_workers=1,
        infer_timeout_s=10.0,
        train_timeout_s=30.0,
        use_mock_ai=True,
    )


def _seed_files(seed_dir: Path) -> None:
    seed_dir.mkdir(parents=True, exist_ok=True)
    (seed_dir / "default.ckpt").write_bytes(b"mock-ckpt")
    (seed_dir / "default_prototype.npy").write_bytes(b"mock-proto")


def _free_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.bind(("127.0.0.1", 0))
        return int(s.getsockname()[1])


def _req(base: str, method: str, path: str, body=None, headers: dict[str, str] | None = None) -> tuple[int, dict]:
    data = json.dumps(body).encode("utf-8") if body is not None else None
    hdrs = {"Content-Type": "application/json"} if data is not None else {}
    if headers:
        hdrs.update(headers)
    req = urllib.request.Request(base + path, data=data, headers=hdrs, method=method)
    try:
        with urllib.request.urlopen(req, timeout=5) as resp:
            return resp.status, json.loads(resp.read().decode("utf-8"))
    except urllib.error.HTTPError as exc:
        raw = exc.read().decode("utf-8", errors="replace")
        return exc.code, json.loads(raw) if raw.startswith("{") else {"detail": raw}


class TestPureAiService(unittest.TestCase):
    def test_storage_seed_delete_and_orphan_cleanup(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            seed_dir = root / "seed"
            model_dir = root / "models"
            _seed_files(seed_dir)

            storage = LocalModelStorage(model_dir, seed_dir=seed_dir)
            storage.seed_default_model()
            self.assertTrue(storage.file_status("default")["file_ok"])

            (model_dir / "m_orphan1.ckpt").write_bytes(b"x")
            (model_dir / "m_orphan1_prototype.npy").write_bytes(b"y")
            (model_dir / ".m_orphan1.ckpt.123.tmp").write_bytes(b"z")
            removed = storage.cleanup_orphans({"default"})
            self.assertEqual(len(removed), 3)
            with self.assertRaises(ValueError):
                storage.delete_model_files("default")

    def test_fastapi_db_free_infer_train_cancel_cleanup(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            seed_dir = root / "seed"
            model_dir = root / "models"
            _seed_files(seed_dir)
            cfg = _make_settings(model_dir, seed_dir)
            app = create_app(cfg, storage=LocalModelStorage(model_dir, seed_dir=seed_dir))
            port = _free_port()
            server = uvicorn.Server(uvicorn.Config(app, host="127.0.0.1", port=port, log_level="error"))
            t = threading.Thread(target=server.run, daemon=True)
            t.start()
            base = f"http://127.0.0.1:{port}"
            hdr = {"X-Internal-Token": "test-token"}

            try:
                for _ in range(50):
                    if server.started:
                        break
                    time.sleep(0.05)

                # 1) 헬스 프로브 (DB 없이 200)
                st_live, _ = _req(base, "GET", "/health/live")
                self.assertEqual(st_live, 200)
                st_ready, ready = _req(base, "GET", "/health/ready")
                self.assertEqual(st_ready, 200)
                self.assertEqual(ready["role"], "ai")
                self.assertNotIn("db_ok", ready)

                # 2) 잘못된 내부 토큰 401
                st_unauth, _ = _req(base, "POST", "/internal/ai/infer", {"fileKey": "default", "features": [0.1] * 320})
                self.assertEqual(st_unauth, 401)

                # 3) 특징 배열 단건·배치 추론
                feat = [0.5] * 320
                st_s, body_s = _req(base, "POST", "/internal/ai/infer", {"fileKey": "default", "features": feat}, hdr)
                self.assertEqual(st_s, 200)
                self.assertTrue(body_s["ok"])
                self.assertIsInstance(body_s["score"], float)

                st_b, body_b = _req(base, "POST", "/internal/ai/infer", {"fileKey": "default", "items": [feat, feat]}, hdr)
                self.assertEqual(st_b, 200)
                self.assertEqual(len(body_b["scores"]), 2)

                # 4) 비동기 특징 배열 학습 -> 완료 상태 조회 -> 삭제
                fk = "m_0123456789abcdef0123456789abcdef"
                st_tr, _ = _req(
                    base,
                    "POST",
                    "/internal/ai/train",
                    {"modelId": 42, "fileKey": fk, "features": [feat] * 6, "params": {"epochs": 2}},
                    hdr,
                )
                self.assertEqual(st_tr, 202)

                status_body: dict = {}
                for _ in range(40):
                    _, status_body = _req(base, "GET", "/internal/ai/train/42", headers=hdr)
                    if status_body.get("status") != "training":
                        break
                    time.sleep(0.05)
                self.assertEqual(status_body.get("status"), "ready")
                self.assertGreater(status_body.get("threshold", 0), 0)
                self.assertEqual(status_body.get("sampleCount"), 6)

                # 5) 모델 파일 삭제 및 고아 정리
                st_del, body_del = _req(base, "DELETE", f"/internal/ai/models/{fk}", headers=hdr)
                self.assertEqual(st_del, 200)
                self.assertTrue(body_del["ok"])

                (model_dir / "m_stale999.ckpt").write_bytes(b"stale")
                st_cl, body_cl = _req(base, "POST", "/internal/ai/models/cleanup", {"validFileKeys": ["default"]}, hdr)
                self.assertEqual(st_cl, 200)
                self.assertIn("m_stale999.ckpt", body_cl["removed"])
            finally:
                server.should_exit = True
                t.join(timeout=5)


if __name__ == "__main__":
    unittest.main()
