"""진동/초음파 분석 API 계산 및 매시간 통계용 세트·패킷 SRSS 계산.

- POST /internal/compute/vibration       (packetIds 기반 DB 조회 -> RAW/FFT/Welch PSD/SRSS/IFFT)
- POST /internal/compute/vibration-frame (수신 모니터·fft-check 전용, DB 순단 대비)
- POST /internal/compute/ultrasonic      (packetIds 기반 DB 조회 -> M·추정 dB SPL)
- compute_adxl_set_stats / compute_piezo_packet_stats (통계 워커용 ISO 20816-3 SRSS mm/s)
"""

from __future__ import annotations

import copy
import math
from typing import Any

import numpy as np

from app import limits, mems, signal_proc as sp, ultrasonic_db
from app.decode import decode_ultrasonic_hex, decode_vibration_hex, group_adxl_complete_sets
from app.view_pack import envelope_index, pack_pair, take

PIEZO_RAW_UNITS = ("자동 (g/mg/µg)", "Count", "mV", "g", "mg", "µg")
PIEZO_FFT_UNITS = ("자동 (g RMS)", "Count Peak", "mV Peak", "g Peak", "g RMS", "mm/s RMS")
PIEZO_WINDOWS = ("Blackman", "Hann", "Hamming", "Rectangular")
ADXL_RAW_UNITS = ("자동 (g/mg/µg)", "Count", "g", "mg", "µg")
ADXL_FFT_UNITS = ("자동 (g RMS)", "Count Peak", "g Peak", "g RMS", "mm/s RMS")

DEFAULT_STAT_FILTERS = {
    "hpf": {"on": True, "hz": 10.0, "order": 4},
    "lpf": {"on": True, "hz": 1000.0, "order": 4},
    "notch": {"on": False, "hz": 975.0, "width": 20.0},
}
DEFAULT_STAT_PSD = {"segment": "전체", "overlap": 50.0, "target": 30}
DEFAULT_STAT_PIEZO = {"vmax": 3.89, "amax": 4096.0, "sensitivity": 100.0}

FFT_CHECK_NOTE = (
    "① 입력 -> ② 양측 FFT -> ③ 단측 FFT | "
    "② 복소수 FFT -> ④ IFFT 복원 · 평균 제거/SRSS/물리단위 보정은 검증 제외"
)


def _flag(value: Any, default: bool = False) -> bool:
    if value is None:
        return default
    if isinstance(value, bool):
        return value
    return str(value).strip().lower() not in {"0", "false", "off", "no", ""}


def _num(value: Any, default: float) -> float:
    try:
        n = float(value)
        return n if np.isfinite(n) else float(default)
    except (TypeError, ValueError):
        return float(default)


def _merge(base: dict[str, Any], raw: dict[str, Any] | None) -> dict[str, Any]:
    if not isinstance(raw, dict):
        return copy.deepcopy(base)
    out = copy.deepcopy(base)
    for k, v in raw.items():
        if isinstance(v, dict) and isinstance(out.get(k), dict):
            out[k] = _merge(out[k], v)
        else:
            out[k] = v
    return out


def _filter_block(hpf_hz: float, lpf_hz: float) -> dict[str, Any]:
    return {
        "HPF": {"raw": False, "fft": False, "freq": hpf_hz, "extra": 4},
        "LPF": {"raw": False, "fft": False, "freq": lpf_hz, "extra": 4, "auto": True},
        "Notch": {"raw": False, "fft": False, "freq": 975.0, "extra": 20.0},
    }


def default_analysis_options(db: Any | None = None) -> dict[str, Any]:
    return {
        "fft_log_x": False,
        "fft_log_y": False,
        "fft_avg": False,
        "fft_avg_count": "16",
        "psd": {"on": False, "segment": "전체", "overlap": 50.0, "target": 30},
        "piezo": {
            "raw_unit": PIEZO_RAW_UNITS[0],
            "fft_unit": PIEZO_FFT_UNITS[0],
            "vmax": 3.89,
            "amax": 4096.0,
            "sensitivity": 100.0,
            "window": "Blackman",
            "window_correction": sp.DEFAULT_WINDOW_CORRECTION,
            "window_n": "전체",
            "filters": _filter_block(10.0, 3000.0),
        },
        "adxl": {
            "axes": {"X": True, "Y": True, "Z": True, "gN": True, "SRSS": True},
            "raw_unit": ADXL_RAW_UNITS[0],
            "fft_unit": ADXL_FFT_UNITS[0],
            "g_per_lsb": mems.load_mems_g_per_lsb(db),
            "window": "Blackman",
            "window_correction": sp.DEFAULT_WINDOW_CORRECTION,
            "window_n": "전체",
            "beta": 8.6,
            "filters": _filter_block(10.0, 1000.0),
            "correction": mems.load_mems_correction(db),
            "rpm": 1800.0,
            "rot_axis": "X",
            "rot_type": "미지정",
        },
    }


def resolve_options(raw: dict[str, Any] | None, db: Any | None = None) -> dict[str, Any]:
    return _merge(default_analysis_options(db), raw)


def _filter_kwargs(filters: dict[str, Any] | None, kind: str) -> dict[str, Any]:
    filters = filters or {}
    hpf = filters.get("HPF") or {}
    lpf = filters.get("LPF") or {}
    notch = filters.get("Notch") or {}
    field = "raw" if kind == "RAW" else "fft"
    return {
        "hpf": _flag(hpf.get(field)),
        "hp_cutoff": _num(hpf.get("freq"), 10.0),
        "hp_order": max(1, int(_num(hpf.get("extra"), 4))),
        "lpf": _flag(lpf.get(field)),
        "lp_cutoff": None if _flag(lpf.get("auto")) else _num(lpf.get("freq"), 3000.0),
        "lp_order": max(1, int(_num(lpf.get("extra"), 4))),
        "notch": _flag(notch.get(field)),
        "notch_center": _num(notch.get("freq"), 975.0),
        "notch_width": _num(notch.get("extra"), 20.0),
    }


def _window_n(value: Any) -> int | None:
    text = str(value or "전체").strip()
    if text in {"", "전체", "0"}:
        return None
    count = int(float(text))
    if count < 2:
        raise ValueError("FFT Window N은 2 이상이어야 합니다")
    return count


def _scaled_unit(values: list[np.ndarray], suffix: str) -> tuple[float, str]:
    finite = []
    for item in values:
        data = np.asarray(item, dtype=np.float64)
        if data.size and np.any(np.isfinite(data)):
            finite.append(float(np.max(np.abs(data[np.isfinite(data)]))))
    maxval = max(finite) if finite else 0.0
    if maxval < 0.001:
        return 1e6, "µg" + suffix
    if maxval < 1.0:
        return 1e3, "mg" + suffix
    return 1.0, "g" + suffix


def _decimate_xy(x_values: np.ndarray, y_values: np.ndarray, limit: int = 160) -> tuple[list[float], list[float]]:
    x_data = np.asarray(x_values, dtype=np.float64)
    y_data = np.asarray(y_values, dtype=np.float64)
    count = min(x_data.size, y_data.size)
    if count == 0:
        return [], []
    step = max(1, int(np.ceil(count / float(limit))))
    index = np.arange(0, count, step)
    if int(index[-1]) != count - 1:
        index = np.append(index, count - 1)
    return [float(v) for v in x_data[index]], [float(v) for v in y_data[index]]


def fft_check_frames(records: list[tuple[str, np.ndarray, float]], title: str = "") -> dict[str, Any]:
    axes_out = []
    for label, samples, fs in records:
        diag = sp.fft_roundtrip_diagnostic(samples, fs)
        two_f, two_y = _decimate_xy(diag["f"], diag["magnitude"])
        one_f, one_y = _decimate_xy(diag["single_f"], diag["single_magnitude"])
        axes_out.append({
            "label": str(label),
            "passed": bool(diag["passed"]),
            "max_error": float(diag["max_error"]),
            "rms_error": float(diag["rms_error"]),
            "imag_error": float(diag["imag_error"]),
            "n": int(diag["n"]),
            "fs": float(diag["fs"]),
            "text": sp.fft_diagnostic_text(diag, str(label)),
            "two_sided": {"f": two_f, "y": two_y},
            "single_sided": {"f": one_f, "y": one_y},
        })
    if not axes_out:
        return {"ok": False, "passed": None, "title": title, "note": FFT_CHECK_NOTE, "message": "선택된 RAW 데이터가 없습니다.", "axes": []}
    passed = all(item["passed"] for item in axes_out)
    return {
        "ok": True,
        "passed": passed,
        "title": title,
        "note": FFT_CHECK_NOTE,
        "message": "IFFT PASS" if passed else "IFFT FAIL",
        "axes": axes_out,
    }


def _compute_psd_axis(
    sensor: str,
    samples: np.ndarray,
    fs: float,
    options: dict[str, Any],
    unit: str,
    *,
    max_segments: int | None = None,
) -> tuple[np.ndarray, np.ndarray, int]:
    psd_opt = options.get("psd") or {}
    seg_text = str(psd_opt.get("segment") or "전체").strip()
    if seg_text not in sp.PSD_SEGMENTS:
        raise ValueError(f"PSD 구간 N 오류: {seg_text}")
    segment = None if seg_text == "전체" else int(seg_text)
    overlap = _num(psd_opt.get("overlap"), 50.0)
    block = options["piezo"] if sensor == "PIEZO" else options["adxl"]
    window = str(block.get("window") or "Blackman").strip()
    if window not in sp.FFT_WINDOWS:
        window = "Blackman"
    beta = _num(block.get("beta"), 8.6) if sensor == "ADXL" else 8.6

    src = sp.spectral_filter(samples - np.mean(samples), fs, **_filter_kwargs(block.get("filters"), "FFT"))
    freq, power, used = sp.welch_packet_psd(src, fs, window, segment, overlap, beta, max_segments=max_segments)

    if sensor == "PIEZO":
        if unit != "Count":
            scale = 1000.0 * _num(block.get("vmax"), 3.89) / _num(block.get("amax"), 4096.0)
            if unit != "mV":
                scale /= _num(block.get("sensitivity"), 100.0)
            power = power * (scale ** 2)
    else:
        if unit != "Count":
            scale = _num(block.get("g_per_lsb"), mems.MEMS_DEFAULT_G_PER_LSB)
            power = power * (scale ** 2)
        corr = mems.validate_mems_correction(block.get("correction"))
        freq, amp = mems.corrected_mems_fft(freq, np.sqrt(power), corr, apply_sensitivity=(unit != "Count"))
        power = amp ** 2
        if corr["frequency_enabled"]:
            power = power * corr["frequency_divisor"]

    if unit == "mm/s":
        pos = freq > 0
        vel = np.zeros_like(power)
        vel[pos] = power[pos] * (sp.G0 / (2.0 * np.pi * freq[pos])) ** 2
        power = vel
    return np.asarray(freq, dtype=np.float64), np.asarray(power, dtype=np.float64), int(used)


def compute_vibration_from_frames(
    sensor_type: str,
    frames: list[dict[str, Any]],
    options_raw: dict[str, Any] | None = None,
    *,
    mode: str = "curves",
    device: str = "",
    db: Any | None = None,
) -> dict[str, Any]:
    """진동 프레임(HEX) 목록을 받아 RAW/FFT/PSD/SRSS 또는 IFFT 검증 결과를 계산한다(DB 없어도 동작)."""
    sensor = "PIEZO" if str(sensor_type or "").upper() == "PIEZO" else "ADXL"
    options = resolve_options(options_raw, db=db)

    decoded_axes: dict[str, tuple[np.ndarray, float]] = {}
    for frame in frames:
        axis = str(frame.get("axis") or ("PIEZO" if sensor == "PIEZO" else "X")).strip().upper()
        sr_code = frame.get("sampleRateCode") if "sampleRateCode" in frame else frame.get("sample_rate")
        scount = frame.get("sampleCount") if "sampleCount" in frame else frame.get("sample_count")
        hx = frame.get("sensorDataHex") if "sensorDataHex" in frame else frame.get("sensor_data_hex")
        new_proto = bool(frame.get("newProtocol", True))
        samples, fs = decode_vibration_hex(sensor, str(hx or ""), sr_code, num_samples=scount, new_protocol=new_proto)
        decoded_axes[axis] = (samples, fs)

    if not decoded_axes:
        raise ValueError("계산할 진동 프레임이 없습니다.")

    if mode == "fft_check":
        recs = [(axis, samples, fs) for axis, (samples, fs) in decoded_axes.items()]
        return fft_check_frames(recs, title=device or sensor)

    psd_on = _flag((options.get("psd") or {}).get("on"))
    limit_val = limits.ZONE_LIMIT_DEFAULT
    if db is not None and device:
        row = db.get_srss_limit_row(device)
        if row is not None and row.get("limit_mm_s"):
            limit_val = float(row["limit_mm_s"])

    if sensor == "PIEZO":
        axis_key = next(iter(decoded_axes))
        raw, fs = decoded_axes[axis_key]
        piezo = options["piezo"]
        vmax = _num(piezo.get("vmax"), 3.89)
        amax = _num(piezo.get("amax"), 4096.0)
        sens = _num(piezo.get("sensitivity"), 100.0)
        scale = 1000.0 * vmax / amax
        g_per_count = scale / sens
        centered = raw - np.mean(raw)
        raw_wave = sp.spectral_filter(centered, fs, **_filter_kwargs(piezo.get("filters"), "RAW"))
        fft_src = sp.spectral_filter(centered, fs, **_filter_kwargs(piezo.get("filters"), "FFT"))

        raw_mode = piezo.get("raw_unit") if piezo.get("raw_unit") in PIEZO_RAW_UNITS else PIEZO_RAW_UNITS[0]
        fft_mode = piezo.get("fft_unit") if piezo.get("fft_unit") in PIEZO_FFT_UNITS else PIEZO_FFT_UNITS[0]
        if raw_mode.startswith("자동"):
            rf, r_unit = _scaled_unit([raw_wave * g_per_count], "")
            rf *= g_per_count
        else:
            rf, r_unit = {
                "Count": (1.0, "Count"),
                "mV": (scale, "mV"),
                "g": (g_per_count, "g"),
                "mg": (g_per_count * 1e3, "mg"),
                "µg": (g_per_count * 1e6, "µg"),
            }[raw_mode]
        t_ms = np.arange(raw.size, dtype=np.float64) / fs * 1000.0
        pt, py = pack_pair(t_ms, raw_wave * rf)

        window = piezo.get("window") if piezo.get("window") in PIEZO_WINDOWS else "Blackman"
        win_n = _window_n(piezo.get("window_n"))
        corr_mode = sp.window_correction_mode(piezo.get("window_correction"))
        win_factor = sp.window_correction_label(sp.fft_window(win_n or raw.size, window), corr_mode)

        if psd_on:
            base_u = "Count" if fft_mode == "Count Peak" else ("mV" if fft_mode == "mV Peak" else ("mm/s" if fft_mode == "mm/s RMS" else "g"))
            freq, dens, used = _compute_psd_axis("PIEZO", raw, fs, options, base_u, max_segments=int(_num(options["psd"].get("target"), 30)))
            df = float(freq[1] - freq[0]) if len(freq) > 1 else 0.0
            rms_val = float(np.sqrt(max(0.0, float(np.sum(dens)) * df))) if df > 0 else None
            pf, p_y = pack_pair(freq / 1000.0, dens)
            return {
                "kind": "waveform",
                "sensorType": "PIEZO",
                "x_label": "Time (ms)",
                "y_label": f"PIEZO {r_unit}",
                "fft_x_label": "Frequency (kHz)",
                "fft_label": f"({base_u})²/Hz",
                "series": {"PIEZO": {"t": pt, "y": py}},
                "fft": {"PIEZO": {"f": pf, "y": p_y}},
                "psd": {"on": True, "unit": base_u, "segments": {"PIEZO": used}, "axis_rms": {"PIEZO": rms_val}},
                "window_correction": corr_mode,
                "window_factor": win_factor,
                "fft_log_x": _flag(options.get("fft_log_x")),
                "fft_log_y": _flag(options.get("fft_log_y")),
                "info": f"PIEZO N={raw.size} Fs={fs:g} PSD RMS={rms_val:.6g} {base_u}" if rms_val is not None else f"PIEZO N={raw.size} Fs={fs:g}",
            }

        freq, peak = sp.fft_peak(fft_src, fs, window, win_n, correction=corr_mode)
        grms = peak * g_per_count / np.sqrt(2.0)
        if fft_mode.startswith("자동"):
            ff, f_label = _scaled_unit([grms[1:]], " RMS")
            spec = grms * ff
        elif fft_mode == "mm/s RMS":
            spec = np.zeros_like(grms)
            pos = freq > 0
            spec[pos] = grms[pos] * sp.G0 / (2.0 * np.pi * freq[pos])
            f_label = "mm/s RMS"
        else:
            us, f_label = {
                "Count Peak": (1.0, "Count Peak"),
                "mV Peak": (scale, "mV Peak"),
                "g Peak": (g_per_count, "g Peak"),
                "g RMS": (g_per_count / np.sqrt(2.0), "g RMS"),
            }[fft_mode]
            spec = peak * us
        pf, p_y = pack_pair(freq / 1000.0, spec)
        return {
            "kind": "waveform",
            "sensorType": "PIEZO",
            "x_label": "Time (ms)",
            "y_label": f"PIEZO {r_unit}",
            "fft_x_label": "Frequency (kHz)",
            "fft_label": f_label,
            "series": {"PIEZO": {"t": pt, "y": py}},
            "fft": {"PIEZO": {"f": pf, "y": p_y}},
            "window_correction": corr_mode,
            "window_factor": win_factor,
            "fft_log_x": _flag(options.get("fft_log_x")),
            "fft_log_y": _flag(options.get("fft_log_y")),
            "info": f"PIEZO N={raw.size} Fs={fs:g}",
        }

    # ---------------- ADXL (X/Y/Z) ----------------
    adxl = options["adxl"]
    g_per_lsb = _num(adxl.get("g_per_lsb"), mems.MEMS_DEFAULT_G_PER_LSB)
    lsb = 1.0 / g_per_lsb
    corr = mems.validate_mems_correction(adxl.get("correction"))
    raw_mode = adxl.get("raw_unit") if adxl.get("raw_unit") in ADXL_RAW_UNITS else ADXL_RAW_UNITS[0]
    fft_mode = adxl.get("fft_unit") if adxl.get("fft_unit") in ADXL_FFT_UNITS else ADXL_FFT_UNITS[0]
    window = str(adxl.get("window") or "Blackman").strip()
    if window not in sp.FFT_WINDOWS:
        window = "Blackman"
    beta = _num(adxl.get("beta"), 8.6)
    win_n = _window_n(adxl.get("window_n"))
    corr_mode = sp.window_correction_mode(adxl.get("window_correction"))

    raws = []
    ffts = []
    for axis in ("X", "Y", "Z"):
        if axis not in decoded_axes:
            continue
        raw, fs = decoded_axes[axis]
        wave = sp.spectral_filter(raw, fs, **_filter_kwargs(adxl.get("filters"), "RAW"))
        fft_src = sp.spectral_filter(raw, fs, **_filter_kwargs(adxl.get("filters"), "FFT"))
        freq, amp = sp.fft_peak(fft_src, fs, window, win_n, beta, correction=corr_mode)
        raws.append((axis, wave, fs, raw))
        ffts.append((axis, freq, amp))

    if raw_mode.startswith("자동"):
        raw_scale, raw_label = _scaled_unit([w / lsb for _, w, _, _ in raws], "")
        raw_scale /= lsb
    else:
        raw_scale, raw_label = {
            "Count": (1.0, "Count"),
            "g": (1.0 / lsb, "g"),
            "mg": (1000.0 / lsb, "mg"),
            "µg": (1e6 / lsb, "µg"),
        }[raw_mode]

    series_out: dict[str, dict[str, list[float]]] = {}
    for axis, wave, fs, _raw in raws:
        t_ms = np.arange(wave.size, dtype=np.float64) / fs * 1000.0
        pt, py = pack_pair(t_ms, wave * raw_scale)
        series_out[axis] = {"t": pt, "y": py}

    if psd_on:
        base_u = "Count" if fft_mode == "Count Peak" else ("mm/s" if fft_mode == "mm/s RMS" else "g")
        fft_out: dict[str, dict[str, list[float]]] = {}
        axis_rms: dict[str, float] = {}
        dens_map: dict[str, tuple[np.ndarray, np.ndarray]] = {}
        segs: dict[str, int] = {}
        target = int(_num((options.get("psd") or {}).get("target"), 30))
        for axis, _wave, fs, raw in raws:
            f_a, d_a, used = _compute_psd_axis("ADXL", raw, fs, options, base_u, max_segments=target)
            pf, py = pack_pair(f_a / 1000.0, d_a)
            fft_out[axis] = {"f": pf, "y": py}
            segs[axis] = used
            dens_map[axis] = (f_a, d_a)
            if len(f_a) > 1:
                axis_rms[axis] = float(np.sqrt(max(0.0, float(np.sum(d_a)) * float(f_a[1] - f_a[0]))))

        srss_level = None
        gn_out: dict[str, Any] = {"ok": False, "f": [], "y": []}
        if all(a in dens_map for a in ("X", "Y", "Z")):
            xf = dens_map["X"][0]
            if len(xf) > 1 and all(np.array_equal(dens_map[a][0], xf) for a in ("Y", "Z")):
                comb = sum(dens_map[a][1] for a in ("X", "Y", "Z"))
                srss_level = float(np.sqrt(max(0.0, float(np.sum(comb)) * float(xf[1] - xf[0]))))
                gf, gy = pack_pair(xf / 1000.0, comb)
                gn_out = {"ok": True, "f": gf, "y": gy, "text": "XYZ 합성 PSD"}
        return {
            "kind": "waveform",
            "sensorType": "ADXL",
            "x_label": "Time (ms)",
            "y_label": f"ADXL {raw_label}",
            "fft_x_label": "Frequency (kHz)",
            "fft_label": f"({base_u})²/Hz",
            "series": series_out,
            "fft": fft_out,
            "gn": gn_out,
            "psd": {
                "on": True,
                "unit": base_u,
                "level": srss_level,
                "limit_value": limit_val if base_u == "mm/s" else None,
                "axis_rms": axis_rms,
                "segments": segs,
            },
            "fft_log_x": _flag(options.get("fft_log_x")),
            "fft_log_y": _flag(options.get("fft_log_y")),
            "info": " | ".join(f"{a} PSD RMS={v:.6g} {base_u}" for a, v in axis_rms.items()),
        }

    # 일반 FFT 모드
    if fft_mode.startswith("자동"):
        fft_scale, fft_label = _scaled_unit([amp / lsb / np.sqrt(2.0) for _, _, amp in ffts], " RMS")
        auto_gain = float(fft_scale)
    else:
        auto_gain = 1.0
        fft_label = fft_mode

    fft_out = {}
    converted_map: dict[str, tuple[np.ndarray, np.ndarray]] = {}
    for axis, freq, amp in ffts:
        vals = np.asarray(amp, dtype=np.float64)
        if fft_mode != "Count Peak":
            vals = vals * g_per_lsb
        if fft_mode not in ("Count Peak", "g Peak"):
            vals = vals / np.sqrt(2.0)
        sf, sa = mems.corrected_mems_fft(freq, vals, corr, apply_sensitivity=(fft_mode != "Count Peak"))
        if fft_mode == "mm/s RMS":
            vel = np.zeros_like(sa)
            pos = sf > 0
            vel[pos] = sa[pos] * sp.G0 / (2.0 * np.pi * sf[pos])
            sa = vel
        sa = sa * auto_gain
        converted_map[axis] = (sf, sa)
        pf, py = pack_pair(sf / 1000.0, sa)
        fft_out[axis] = {"f": pf, "y": py}

    # SRSS 스칼라 계산 (완전한 XYZ)
    srss_out: dict[str, Any] = {"ok": False, "level": None, "unit": "", "text": "", "f": [], "y": []}
    if all(a in decoded_axes for a in ("X", "Y", "Z")):
        powers = []
        last_f = None
        for axis in ("X", "Y", "Z"):
            raw_a, fs_a = decoded_axes[axis]
            nn = int(raw_a.size if win_n is None else win_n)
            f_src = sp.spectral_filter(raw_a, fs_a, **_filter_kwargs(adxl.get("filters"), "FFT"))
            f_p, pk = sp.fft_peak(f_src, fs_a, window, win_n, beta)
            sc = 1.0 if fft_mode == "Count Peak" else g_per_lsb
            cf, cp = mems.corrected_mems_fft(f_p, pk * sc, corr, apply_sensitivity=(fft_mode != "Count Peak"))
            if fft_mode == "mm/s RMS":
                vel = np.zeros_like(cp)
                pos = cf > 0
                vel[pos] = cp[pos] * sp.G0 / (2.0 * np.pi * cf[pos])
                cp = vel
            aw = sp.fft_window(nn, window, beta)
            powers.append(sp.srss_axis_power(cp, nn, aw) * (sp.srss_window_ratio(aw, corr_mode) ** 2))
            last_f = cf
        level = float(np.sqrt(float(np.sum(powers))))
        if fft_mode.startswith("자동"):
            level *= auto_gain
            u = fft_label
        elif fft_mode == "Count Peak":
            u = "Count RMS"
        elif fft_mode == "mm/s RMS":
            u = "mm/s RMS"
        else:
            u = "g RMS"
        srss_out = {
            "ok": True,
            "level": level,
            "unit": u,
            "text": f"SRSS = {level:.6g} {u} | SRSS {sp.srss_mode_text(corr_mode)}",
            "f": [float(last_f[0] / 1000.0), float(last_f[-1] / 1000.0)] if last_f is not None and len(last_f) else [],
            "y": [level, level] if last_f is not None and len(last_f) else [],
        }

    return {
        "kind": "waveform",
        "sensorType": "ADXL",
        "x_label": "Time (ms)",
        "y_label": f"ADXL {raw_label}",
        "fft_x_label": "Frequency (kHz)",
        "fft_label": fft_label,
        "series": series_out,
        "fft": fft_out,
        "srss": srss_out,
        "srss_limit": {"ok": fft_mode == "mm/s RMS", "value": limit_val, "device": device},
        "window_correction": corr_mode,
        "fft_log_x": _flag(options.get("fft_log_x")),
        "fft_log_y": _flag(options.get("fft_log_y")),
        "info": " | ".join(f"{a} N={len(r)} Fs={f:g}" for a, _, f, r in raws),
    }


def compute_vibration_packets(
    db: Any,
    packet_ids: list[int],
    options_raw: dict[str, Any] | None = None,
    *,
    mode: str = "curves",
) -> dict[str, Any]:
    rows = db.fetch_packets_by_ids(packet_ids)
    if not rows:
        raise ValueError("요청한 packetIds에 해당하는 패킷이 없습니다.")
    sensor_type = str(rows[0]["sensor_type"]).upper()
    if sensor_type not in ("PIEZO", "ADXL"):
        raise ValueError(f"진동 패킷이 아닙니다: {sensor_type}")
    device = str(rows[0]["mac"])
    frames = [
        {
            "axis": str(r["axis"] or ("PIEZO" if sensor_type == "PIEZO" else "X")),
            "sampleRateCode": r["sample_rate"],
            "sampleCount": r["sample_count"],
            "sensorDataHex": r["sensor_data_hex"],
            "newProtocol": bool(r.get("acq_status")),
        }
        for r in rows
    ]
    result = compute_vibration_from_frames(sensor_type, frames, options_raw, mode=mode, device=device, db=db)
    result["packetIds"] = [int(r["id"]) for r in rows]
    result["mac"] = device
    return result


def compute_ultrasonic_packets(db: Any, packet_ids: list[int]) -> dict[str, Any]:
    rows = db.fetch_packets_by_ids(packet_ids)
    if not rows:
        raise ValueError("요청한 packetIds에 해당하는 패킷이 없습니다.")
    db_cfg = ultrasonic_db.load_config(db)
    formula = ultrasonic_db.describe(db_cfg)
    items = []
    for row in rows:
        amp, freq, meta = decode_ultrasonic_hex(row["sensor_data_hex"])
        level = ultrasonic_db.to_db_spl(freq, amp, db_cfg)
        idx = envelope_index(amp)
        db_spl = [None if not np.isfinite(v) else round(float(v), 6) for v in level[idx]]
        peak_i = int(np.argmax(amp)) if amp.size else 0
        items.append({
            "packetId": int(row["id"]),
            "mac": str(row["mac"]),
            "receivedAt": str(row["received_at"]),
            "freqKhz": take(freq, idx, x_axis=True),
            "magnitude": take(amp, idx),
            "dbSpl": db_spl,
            "dbLabel": ultrasonic_db.UNIT_LABEL,
            "dbFormula": formula,
            "info": (
                f"시작 {meta['minKhz']} kHz / 간격 {meta['intervalHz']} Hz / 320 bins"
                f" | peak {freq[peak_i]:.3f} kHz : {amp[peak_i]:.6g}"
            ),
        })
    return {"items": items, "dbFormula": formula}


# ---------------- 매시간 진동 통계용 (stat_profile 기반) ----------------
def default_stat_profile_settings(db: Any | None = None) -> dict[str, Any]:
    return {
        "g_per_lsb": mems.load_mems_g_per_lsb(db),
        "correction": mems.load_mems_correction(db),
        "filters": copy.deepcopy(DEFAULT_STAT_FILTERS),
        "window": {"name": "Blackman", "beta": 8.6},
        "psd": dict(DEFAULT_STAT_PSD),
        "piezo": dict(DEFAULT_STAT_PIEZO),
    }


def _stat_options_for_fs(settings: dict[str, Any], fs: float) -> dict[str, Any]:
    options = default_analysis_options(db=None)
    f = settings.get("filters") or DEFAULT_STAT_FILTERS
    nyquist = fs / 2.0

    def usable(key: str, cutoff: float, extra: float = 0.0) -> bool:
        item = f.get(key) or {}
        if not item.get("on"):
            return False
        return 0.0 < cutoff - extra and cutoff + extra < nyquist

    hpf_hz = float((f.get("hpf") or {}).get("hz", 10.0))
    lpf_hz = float((f.get("lpf") or {}).get("hz", 1000.0))
    notch_hz = float((f.get("notch") or {}).get("hz", 975.0))
    notch_w = float((f.get("notch") or {}).get("width", 20.0))

    hpf_on = usable("hpf", hpf_hz)
    lpf_on = usable("lpf", lpf_hz)
    notch_on = usable("notch", notch_hz, notch_w / 2.0)

    flt = {
        "HPF": {"raw": False, "fft": hpf_on, "freq": hpf_hz, "extra": int((f.get("hpf") or {}).get("order", 4))},
        "LPF": {"raw": False, "fft": lpf_on, "freq": lpf_hz, "extra": int((f.get("lpf") or {}).get("order", 4)), "auto": not lpf_on},
        "Notch": {"raw": False, "fft": notch_on, "freq": notch_hz, "extra": notch_w},
    }
    win = settings.get("window") or {"name": "Blackman", "beta": 8.6}
    options["adxl"]["filters"] = flt
    options["adxl"]["g_per_lsb"] = float(settings.get("g_per_lsb", mems.MEMS_DEFAULT_G_PER_LSB))
    options["adxl"]["correction"] = mems.validate_mems_correction(settings.get("correction"))
    options["adxl"]["window"] = str(win.get("name") or "Blackman")
    options["adxl"]["beta"] = float(win.get("beta", 8.6))

    options["piezo"]["filters"] = copy.deepcopy(flt)
    options["piezo"]["window"] = str(win.get("name") or "Blackman")
    options["piezo"].update(settings.get("piezo") or DEFAULT_STAT_PIEZO)
    options["psd"] = dict(settings.get("psd") or DEFAULT_STAT_PSD, on=True)
    return options


def compute_adxl_set_stats(axis_rows: dict[str, dict[str, Any]], settings: dict[str, Any]) -> dict[str, Any]:
    """완성된 X/Y/Z ADXL 1세트의 SRSS(mm/s) 및 가속도 통계 계산."""
    rates, counts, a_time, a_psd = [], [], [], []
    v_rms: dict[str, float] = {}
    peak = 0.0
    g_per_lsb = float(settings.get("g_per_lsb", mems.MEMS_DEFAULT_G_PER_LSB))
    target = int((settings.get("psd") or DEFAULT_STAT_PSD).get("target", 30))

    for axis in ("X", "Y", "Z"):
        row = axis_rows[axis]
        raw, fs = decode_vibration_hex("ADXL", row["sensor_data_hex"], row.get("sample_rate"), num_samples=row.get("sample_count"))
        if raw.size < 2 or not math.isfinite(fs) or fs <= 0:
            raise ValueError(f"{axis}: 샘플/Fs 오류")
        opts = _stat_options_for_fs(settings, fs)
        rates.append(int(round(fs)))
        counts.append(int(raw.size))
        filtered = sp.spectral_filter(raw - np.mean(raw), fs, **_filter_kwargs(opts["adxl"]["filters"], "FFT"))
        grams = filtered * g_per_lsb
        a_time.append(float(np.sqrt(np.mean(np.square(grams)))))
        peak = max(peak, float(np.max(np.abs(grams))))
        freq, acc, used = _compute_psd_axis("ADXL", raw, fs, opts, "g", max_segments=target)
        if used < 1 or len(freq) < 2:
            raise ValueError(f"{axis}: PSD 구간 부족")
        df = float(freq[1] - freq[0])
        vel = np.zeros_like(acc)
        pos = freq > 0
        vel[pos] = acc[pos] * (sp.G0 / (2.0 * np.pi * freq[pos])) ** 2
        a_psd.append(math.sqrt(max(0.0, float(np.sum(acc)) * df)))
        v_rms[axis] = math.sqrt(max(0.0, float(np.sum(vel)) * df))

    if len(set(rates)) != 1 or len(set(counts)) != 1:
        raise ValueError("X/Y/Z 샘플 수 또는 Fs 불일치")

    return {
        "sample_rate": rates[0],
        "sample_count": counts[0],
        "g_per_lsb": g_per_lsb,
        "rms": math.sqrt(sum(v * v for v in a_time)),
        "peak": peak,
        "srss": math.sqrt(sum(v * v for v in a_psd)),
        "srss_mms": math.sqrt(sum(v * v for v in v_rms.values())),
        "x_mms": v_rms["X"],
        "y_mms": v_rms["Y"],
        "z_mms": v_rms["Z"],
    }


def compute_piezo_packet_stats(row: dict[str, Any], settings: dict[str, Any]) -> dict[str, Any]:
    """PIEZO 패킷 1건의 vRMS(mm/s) 및 가속도 통계 계산."""
    raw, fs = decode_vibration_hex(
        "PIEZO",
        row["sensor_data_hex"],
        row.get("sample_rate"),
        num_samples=row.get("sample_count"),
        new_protocol=bool(row.get("acq_status")),
    )
    if raw.size < 2 or not math.isfinite(fs) or fs <= 0:
        raise ValueError("PIEZO: 샘플/Fs 오류")
    opts = _stat_options_for_fs(settings, fs)
    p = settings.get("piezo") or DEFAULT_STAT_PIEZO
    scale = 1000.0 * float(p["vmax"]) / float(p["amax"]) / float(p["sensitivity"])
    filtered = sp.spectral_filter(raw - np.mean(raw), fs, **_filter_kwargs(opts["piezo"]["filters"], "FFT"))
    grams = filtered * scale
    target = int((settings.get("psd") or DEFAULT_STAT_PSD).get("target", 30))
    freq, acc, used = _compute_psd_axis("PIEZO", raw, fs, opts, "g", max_segments=target)
    if used < 1 or len(freq) < 2:
        raise ValueError("PIEZO: PSD 구간 부족")
    df = float(freq[1] - freq[0])
    vel = np.zeros_like(acc)
    pos = freq > 0
    vel[pos] = acc[pos] * (sp.G0 / (2.0 * np.pi * freq[pos])) ** 2
    return {
        "sample_rate": int(round(fs)),
        "sample_count": int(raw.size),
        "g_per_lsb": scale,
        "rms": float(np.sqrt(np.mean(np.square(grams)))),
        "peak": float(np.max(np.abs(grams))),
        "srss": math.sqrt(max(0.0, float(np.sum(acc)) * df)),
        "srss_mms": math.sqrt(max(0.0, float(np.sum(vel)) * df)),
        "x_mms": None,
        "y_mms": None,
        "z_mms": None,
    }
