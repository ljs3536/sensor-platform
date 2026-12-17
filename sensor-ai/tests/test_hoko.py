"""HOKO(`ultra_hoko` · `vib_hoko`) 테스트 — torch가 있는 sensor-ai 컨테이너에서 실행.

- 초음파: 320점 스펙트럼 1채널로 학습 → 512점 보간 관측, 기존 파이프 문자열 입력(초음파 추론 경로)으로도 추론.
- 진동: g 파형 3채널(X/Y/Z) 학습 → 이상 성분이 생긴 축의 배율이 정상보다 큼, 채널·길이 불일치 거부.
"""

from __future__ import annotations

import importlib.util
import os
import tempfile
import unittest
from collections import OrderedDict

import numpy as np

HAS_TORCH = importlib.util.find_spec("torch") is not None and importlib.util.find_spec("lightning") is not None


def _ultra(rng: np.random.Generator, peaks: list[int]) -> list[float]:
    x = 0.4 + rng.normal(0.0, 0.01, 320)
    for p in peaks:
        x[max(0, p - 2): p + 3] += 1.5
    return [float(v) for v in x]


def _wave(rng: np.random.Generator, n: int, fs: float, comps: list[tuple[float, float]]) -> list[float]:
    t = np.arange(n) / fs
    x = rng.normal(0.0, 0.004, n)
    for f, a in comps:
        x += a * np.sin(2 * np.pi * f * t + rng.uniform(0, 2 * np.pi))
    return [float(v) for v in x - x.mean()]


@unittest.skipUnless(HAS_TORCH, "torch/lightning 없음 (sensor-ai 컨테이너에서 실행)")
class HokoTorchTest(unittest.TestCase):
    def _train(self, tmp: str, name: str, arch: str, channels: list[str], data: list) -> tuple[dict, str, str]:
        from app.ai import engine_hoko, worker_train
        from app.ai.model_io import save_model_pair

        ckpt = os.path.join(tmp, f"{name}.ckpt")
        proto = os.path.join(tmp, f"{name}_prototype.npy")
        res = engine_hoko.train({"location": name, "arch": arch, "channels": channels, "sensorData": data}, ckpt, proto,
                                epochs=3, lr=1e-3, batch_size=4, threshold_fn=worker_train.calc_threshold,
                                save_fn=save_model_pair)
        return res, ckpt, proto

    def test_ultrasonic_hoko(self) -> None:
        from app.ai import worker_infer

        rng = np.random.default_rng(0)
        normal = [[_ultra(rng, [60])] for _ in range(12)]
        with tempfile.TemporaryDirectory() as tmp:
            res, ckpt, proto = self._train(tmp, "u_hoko", "ultra_hoko", ["ULTRASONIC"], normal)
            self.assertEqual(res["threshold"], 1.0)
            self.assertEqual(res["arch"], "ultra_hoko")
            self.assertEqual(set(res["channelThresholds"]), {"ULTRASONIC"})
            self.assertEqual(np.load(proto).shape, (1, 56))

            model, _ = worker_infer.load_cached_model(OrderedDict(), ckpt, proto)
            self.assertEqual(model["arch"], "hoko")
            self.assertEqual(model["length"], 512, "320점 스펙트럼은 512점으로 보간해 학습")
            ok, _ = worker_infer.infer_bundle(model, [_ultra(rng, [60])])
            bad, _ = worker_infer.infer_bundle(model, [_ultra(rng, [60, 200, 250])])
            self.assertGreater(bad, ok, "새 봉우리가 생긴 스펙트럼 배율이 정상보다 커야 한다")
            # 초음파 기존 추론 경로(파이프 문자열)로 와도 1채널 입력으로 감싸 같은 점수를 낸다
            sig = _ultra(rng, [60])
            same, _ = worker_infer.infer_bundle(model, [sig])
            text = "|".join(format(v, ".9g") for v in sig)
            via_text, _ = worker_infer.infer_bundle(model, [worker_infer.parse_signal_text(text).tolist()])
            self.assertAlmostEqual(same, via_text, places=4)

    def test_vibration_hoko_three_channels(self) -> None:
        from app.ai import worker_infer

        rng = np.random.default_rng(1)
        fs, n = 3200.0, 512

        def sample(extra: bool) -> list[list[float]]:
            x = [(120.0, 0.06)] + ([(450.0, 0.12)] if extra else [])
            return [_wave(rng, n, fs, x), _wave(rng, n, fs, [(120.0, 0.06)]), _wave(rng, n, fs, [(120.0, 0.03)])]

        normal = [sample(False) for _ in range(12)]
        with tempfile.TemporaryDirectory() as tmp:
            res, ckpt, proto = self._train(tmp, "v_hoko", "vib_hoko", ["X", "Y", "Z"], normal)
            self.assertEqual(res["channels"], ["X", "Y", "Z"])
            self.assertLess(res["max"], 1.0)
            model, _ = worker_infer.load_cached_model(OrderedDict(), ckpt, proto)
            ok, ok_d = worker_infer.infer_bundle(model, sample(False))
            bad, bad_d = worker_infer.infer_bundle(model, sample(True))
            self.assertGreater(bad_d["channels"]["X"]["ratio"], ok_d["channels"]["X"]["ratio"])
            self.assertGreaterEqual(bad, 1.0, "강한 새 성분은 이상(배율 ≥ 1)")
            with self.assertRaises(ValueError):
                worker_infer.infer_bundle(model, sample(False)[:1])  # 채널 수 불일치
            with self.assertRaises(ValueError):
                worker_infer.infer_bundle(model, [_wave(rng, 1024, fs, [(120.0, 0.06)])] * 3)  # 길이 불일치


class HokoPrepareTest(unittest.TestCase):
    @unittest.skipUnless(HAS_TORCH, "torch 없음")
    def test_prepare_signal(self) -> None:
        from app.ai.model_hoko import MIN_SIGNAL, prepare_signal

        self.assertEqual(prepare_signal(np.arange(320)).size, MIN_SIGNAL)
        self.assertEqual(prepare_signal(np.zeros(8192)).size, 8192)
        out = prepare_signal(np.linspace(0, 1, 320))
        self.assertAlmostEqual(float(out[0]), 0.0)
        self.assertAlmostEqual(float(out[-1]), 1.0, places=5)


if __name__ == "__main__":
    unittest.main()
