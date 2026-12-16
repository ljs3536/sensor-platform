"""analysis_curves(레거시 graph_curves / graph_psd / analysis_export 이식) 회귀 테스트.

DB 없이 합성 사인파 패킷으로 확인한다:
- 표시 축 체크박스(adxl.axes)와 일반 FFT gN 곡선
- LPF auto(Fs/2 우회) 체크 해제 시 실제 저역 통과
- mm/s RMS에서 SRSS 한계선
- FFT Linear Averaging 상태 문구
- 다중 패킷 PSD 목표 구간 누적과 판정
- 속도 RMS 시간 이력 · ZIP 내보내기(CSV 4종 + 설정 JSON)
"""

from __future__ import annotations

import io
import sys
import unittest
import zipfile
from pathlib import Path

import numpy as np

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from app import analysis_curves as ac  # noqa: E402
from app.vibration_service import resolve_options  # noqa: E402

FS = 3200.0
N = 4096


def _sine(hz: float, amp: float, phase: float = 0.0) -> np.ndarray:
    t = np.arange(N) / FS
    return amp * np.sin(2 * np.pi * hz * t + phase)


def _adxl_packet(no: int, hz: float = 100.0, amp: float = 64.0) -> dict:
    stamp = f"2026-01-01T00:{no:02d}:00"
    packet: dict = {"_meta": {"received_at": stamp, "no": no, "ids": [no * 10 + i for i in range(3)]}}
    for i, axis in enumerate(("X", "Y", "Z")):
        packet[axis] = ac.Wave(_sine(hz, amp * (1 + 0.1 * i), phase=0.3 * i), FS, stamp, no * 10 + i)
    return packet


def _piezo_packet(no: int) -> dict:
    stamp = f"2026-01-01T01:{no:02d}:00"
    return {"_meta": {"received_at": stamp, "no": no, "ids": [no]}, "PIEZO": ac.Wave(_sine(120.0, 300.0) + 2048, FS, stamp, no)}


def _peak_freq(trace: dict) -> float:
    """최대 성분 주파수(Hz). 그래프 X축은 kHz."""
    f = np.asarray(trace["f"], dtype=float)
    y = np.asarray(trace["y"], dtype=float)
    return float(f[int(np.nanargmax(y))]) * 1000.0


def _value_near(trace: dict, hz: float) -> float:
    f = np.asarray(trace["f"], dtype=float) * 1000.0
    y = np.asarray(trace["y"], dtype=float)
    band = np.abs(f - hz) <= 3.0
    return float(np.nanmax(y[band]))


class AnalysisCurvesTest(unittest.TestCase):
    def test_adxl_axes_flags_and_gn(self) -> None:
        opts = resolve_options({"adxl": {"fft_unit": "mm/s RMS"}})
        out = ac.curves("ADXL", [_adxl_packet(1)], 0, opts, device="AA", limit_for=lambda _d: 4.5)
        self.assertEqual(set(out["fft"]), {"X", "Y", "Z"})
        self.assertTrue(out["gn"]["ok"], "일반 FFT에서도 gN 곡선이 있어야 함")
        self.assertTrue(out["srss_limit"]["ok"], "mm/s RMS면 SRSS 한계선")
        self.assertIn("window_factor", out)
        self.assertTrue(out["formula"])

        off = resolve_options({"adxl": {"axes": {"X": True, "Y": False, "Z": False, "gN": False, "SRSS": False}}})
        out2 = ac.curves("ADXL", [_adxl_packet(1)], 0, off, device="AA")
        self.assertEqual(set(out2["fft"]), {"X"})
        self.assertFalse(out2["gn"]["ok"])

    def test_lpf_auto_bypass(self) -> None:
        lpf = {"raw": False, "fft": True, "freq": 20.0, "extra": 4}
        unit = {"fft_unit": "g RMS"}
        bypass = resolve_options({"adxl": dict(unit, filters={"LPF": dict(lpf, auto=True)})})
        active = resolve_options({"adxl": dict(unit, filters={"LPF": dict(lpf, auto=False)})})
        y_bypass = _value_near(ac.curves("ADXL", [_adxl_packet(1)], 0, bypass)["fft"]["X"], 100.0)
        y_active = _value_near(ac.curves("ADXL", [_adxl_packet(1)], 0, active)["fft"]["X"], 100.0)
        self.assertLess(y_active, y_bypass * 0.1, "auto 해제 시 20 Hz LPF가 100 Hz 성분을 깎아야 함")

    def test_fft_linear_averaging(self) -> None:
        packets = [_adxl_packet(i) for i in range(1, 6)]
        opts = resolve_options({"fft_avg": True, "fft_avg_count": "4"})
        out = ac.curves("ADXL", packets, 0, opts)
        self.assertTrue(out["fft_avg"]["on"])
        self.assertIn("4", out["avg_status"])
        self.assertAlmostEqual(_peak_freq(out["fft"]["X"]), 100.0, delta=2.0)

    def test_multi_packet_psd(self) -> None:
        packets = [_adxl_packet(i) for i in range(1, 9)]
        opts = resolve_options({"psd": {"on": True, "segment": "1024", "overlap": 50, "target": 30}, "adxl": {"fft_unit": "mm/s RMS"}})
        out = ac.curves("ADXL", packets, 0, opts, device="AA", limit_for=lambda _d: 4.5)
        psd = out["psd"]
        self.assertTrue(psd["on"])
        self.assertIn(psd["state"], ("ok", "over", "none"))
        self.assertTrue(psd["judgement"].startswith("판정"))
        self.assertTrue(psd["steps"])

    def test_velocity_history_and_export(self) -> None:
        packets = [_adxl_packet(i) for i in range(1, 6)]
        opts = resolve_options({"psd": {"on": True, "segment": "1024"}})
        hist = ac.velocity_history("ADXL", packets, opts, device="AA", limit_for=lambda _d: 4.5)
        self.assertEqual(len(hist["rows"]), 5)
        row = hist["rows"][0]
        for key in ("x", "y", "z", "srss", "over"):
            self.assertIn(key, row)
        self.assertGreater(row["srss"], 0)

        data, meta = ac.export_zip("ADXL", packets, opts, device="AA", limit_for=lambda _d: 4.5)
        names = zipfile.ZipFile(io.BytesIO(data)).namelist()
        self.assertEqual(len([n for n in names if n.endswith(".csv")]), 4)
        self.assertTrue(any(n.endswith(".json") for n in names))
        self.assertIsInstance(meta, dict)

    def test_piezo_curves_and_history(self) -> None:
        packets = [_piezo_packet(i) for i in range(1, 4)]
        out = ac.curves("PIEZO", packets, 0, resolve_options({"piezo": {"fft_unit": "mm/s RMS"}}))
        self.assertIn("PIEZO", out["fft"])
        self.assertAlmostEqual(_peak_freq(out["fft"]["PIEZO"]), 120.0, delta=2.0)
        hist = ac.velocity_history("PIEZO", packets, resolve_options({"psd": {"on": True, "segment": "1024"}}))
        self.assertEqual(len(hist["rows"]), 3)


if __name__ == "__main__":
    unittest.main()
