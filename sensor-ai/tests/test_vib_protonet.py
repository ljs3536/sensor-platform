"""Phase E 진동 ProtoNet(`vib_protonet`) 테스트.

- 실제 torch 학습·추론(torch가 없으면 건너뜀, 컨테이너에서 실행): 정상 스펙트럼으로 학습한 모델이
  정상 표본보다 이상 표본(새 주파수 성분)에 더 큰 배율 점수를 내는지, ADXL 3채널 묶음 저장·로드가 맞는지.
- 모의 워커 HTTP API: 진동 학습 접수·상태·채널별 detail 반환, 입력 오류 400.
"""

from __future__ import annotations

import importlib.util
import json
import os
import tempfile
import unittest
from collections import OrderedDict
from pathlib import Path

import numpy as np

HAS_TORCH = importlib.util.find_spec("torch") is not None and importlib.util.find_spec("lightning") is not None


def _spectrum(rng: np.random.Generator, bins: int, peaks: list[int]) -> list[float]:
    """log10 PSD 비슷한 특징: 바닥 -6 근처 + 지정 칸에 봉우리."""
    x = -6.0 + rng.normal(0.0, 0.08, bins)
    for p in peaks:
        x[max(0, p - 1): p + 2] += 3.0
    return [float(v) for v in x]


@unittest.skipUnless(HAS_TORCH, "torch/lightning 없음 (sensor-ai 컨테이너에서 실행)")
class VibProtoNetTorchTest(unittest.TestCase):
    def test_adxl_three_channel_train_and_infer(self) -> None:
        from app.ai import worker_infer, worker_train

        rng = np.random.default_rng(0)
        bins = 160
        normal = [[_spectrum(rng, bins, [20]), _spectrum(rng, bins, [20]), _spectrum(rng, bins, [40])] for _ in range(12)]
        with tempfile.TemporaryDirectory() as tmp:
            ckpt = os.path.join(tmp, "m_vib.ckpt")
            proto = os.path.join(tmp, "m_vib_prototype.npy")
            hp = {"n_filters": 8, "n_support": 5, "n_query": 8, "lr": 1e-3, "max_epochs": 3}
            res = worker_train.train_vib(
                {"location": "m_vib", "channels": ["X", "Y", "Z"], "sensorData": normal}, ckpt, proto, hp)
            self.assertEqual(res["threshold"], 1.0)
            self.assertEqual(res["channels"], ["X", "Y", "Z"])
            self.assertEqual(set(res["channelThresholds"]), {"X", "Y", "Z"})
            self.assertTrue(all(t >= worker_train.VIB_THRESHOLD_FLOOR for t in res["channelThresholds"].values()))
            self.assertLess(res["max"], 1.0, "검증 정상 표본 배율은 1.0 미만(임계치 = 검증 최대 × 1.3 이상)")
            self.assertEqual(np.load(proto).shape[0], 3)

            cache: OrderedDict = OrderedDict()
            model, _ = worker_infer.load_cached_model(cache, ckpt, proto)
            self.assertIsInstance(model, dict)
            ok_score, ok_detail = worker_infer.infer_vib(
                model, [_spectrum(rng, bins, [20]), _spectrum(rng, bins, [20]), _spectrum(rng, bins, [40])])
            bad_score, bad_detail = worker_infer.infer_vib(
                model, [_spectrum(rng, bins, [20, 90, 120]), _spectrum(rng, bins, [20]), _spectrum(rng, bins, [40])])
            self.assertEqual(set(ok_detail["channels"]), {"X", "Y", "Z"})
            self.assertGreater(bad_detail["channels"]["X"]["ratio"], ok_detail["channels"]["X"]["ratio"],
                               "새 주파수 성분이 생긴 X축 배율이 정상보다 커야 한다")
            self.assertGreaterEqual(bad_score, bad_detail["channels"]["X"]["ratio"])
            with self.assertRaises(ValueError):
                worker_infer.infer_vib(model, [_spectrum(rng, bins, [20])])  # 채널 수 불일치
            with self.assertRaises(ValueError):
                worker_infer.infer_vib(model, [_spectrum(rng, 96, [20])] * 3)  # 길이 불일치

    def test_ultrasonic_checkpoint_layout_unchanged(self) -> None:
        """공통 학습 루틴으로 바꾼 뒤에도 초음파 ckpt는 `model.` 접두어 state_dict + n_filters 형식이다."""
        import torch

        from app.ai import worker_infer, worker_train
        from app.ai.model_io import save_model_pair

        rng = np.random.default_rng(1)
        sig = np.asarray([_spectrum(rng, 320, [50]) for _ in range(8)], dtype=np.float32)
        tr, va = worker_train.split_train_val(sig)
        sd, proto_arr, _scores, thr = worker_train._fit_protonet(
            tr, va, backbone=worker_train.Classifier, n_filters=4, n_support=5, n_query=8, lr=1e-3, max_epochs=1)
        with tempfile.TemporaryDirectory() as tmp:
            ckpt = os.path.join(tmp, "u.ckpt")
            proto = os.path.join(tmp, "u_prototype.npy")
            save_model_pair({"state_dict": {f"model.{k}": v for k, v in sd.items()}, "n_filters": 4}, ckpt, proto_arr, proto)
            bundle = torch.load(ckpt, map_location="cpu", weights_only=False)
            self.assertTrue(all(k.startswith("model.") for k in bundle["state_dict"]))
            model, p = worker_infer.load_cached_model(OrderedDict(), ckpt, proto)
            self.assertNotIsInstance(model, dict)
            self.assertGreater(thr, 0)


class VibApiMockTest(unittest.TestCase):
    """모의 워커 + 실제 uvicorn 서버로 진동 학습·추론 API 계약을 확인한다(test_phase2와 같은 방식)."""

    def test_vib_train_and_infer_contract(self) -> None:
        import threading
        import time

        import uvicorn

        from app.main import create_app
        from app.storage import LocalModelStorage
        from test_phase2 import _free_port, _make_settings, _req, _seed_files

        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            seed_dir, model_dir = root / "seed", root / "models"
            _seed_files(seed_dir)
            app = create_app(_make_settings(model_dir, seed_dir), storage=LocalModelStorage(model_dir, seed_dir=seed_dir))
            port = _free_port()
            server = uvicorn.Server(uvicorn.Config(app, host="127.0.0.1", port=port, log_level="error"))
            threading.Thread(target=server.run, daemon=True).start()
            base = f"http://127.0.0.1:{port}"
            hdr = {"X-Internal-Token": "test-token"}
            try:
                for _ in range(50):
                    if server.started:
                        break
                    time.sleep(0.05)
                feats = [[[0.1] * 64, [0.2] * 64, [0.3] * 64] for _ in range(6)]
                st, body = _req(base, "POST", "/internal/ai/train", {
                    "modelId": 77, "fileKey": "m_vibtest", "arch": "vib_protonet", "channels": ["X", "Y", "Z"],
                    "features": feats}, hdr)
                self.assertEqual(st, 202, body)
                for _ in range(100):
                    _, status = _req(base, "GET", "/internal/ai/train/77", None, hdr)
                    if status["status"] != "training":
                        break
                    time.sleep(0.05)
                self.assertEqual(status["status"], "ready", status)
                self.assertEqual(status["arch"], "vib_protonet")
                self.assertEqual(status["threshold"], 1.0)

                st, body = _req(base, "POST", "/internal/ai/infer",
                                {"fileKey": "m_vibtest", "features": [[1.0, 2.0, 3.0] * 30] * 3}, hdr)
                self.assertEqual(st, 200, body)
                self.assertIn("channels", body["results"][0]["detail"])

                # 채널 수가 다른 학습 입력 → 400, 알 수 없는 구조 → 400
                st, body = _req(base, "POST", "/internal/ai/train", {
                    "modelId": 78, "fileKey": "m_vibbad", "arch": "vib_protonet", "channels": ["X", "Y", "Z"],
                    "features": [[[0.1] * 64] for _ in range(6)]}, hdr)
                self.assertEqual(st, 400, body)
                st, body = _req(base, "POST", "/internal/ai/train", {
                    "modelId": 79, "fileKey": "m_x", "arch": "nope", "features": [[0.1] * 320] * 6}, hdr)
                self.assertEqual(st, 400, body)
                _, health = _req(base, "GET", "/health/ready")
                self.assertIn("vib_protonet", health["engines"])
            finally:
                server.should_exit = True


if __name__ == "__main__":
    unittest.main()
