"""데이터 분석·수신 모니터용 진동 곡선(RAW/FFT/PSD/SRSS/gN), 속도 RMS 이력, ZIP 내보내기 엔진.

역할 및 책임:
- 레거시 `web_db`(graph_curves.py · graph_psd.py · analysis_export.py)와 동일한 신호처리 순서를 재현한다.
- FFT Linear Averaging(`fft_avg`): 패킷마다 필터 -> FFT -> 단위 환산·보정까지 끝낸 진폭을 주파수 빈별로 평균한다.
  기준 패킷과 Fs·N이 다른 패킷은 제외하고 사유를 상태 문구로 남긴다.
- MEMS 표시 축(`adxl.axes` X/Y/Z/gN/SRSS)을 반영하며 일반 FFT에서도 3축 합성 `gN = √(X²+Y²+Z²)` 곡선을 생성한다.
- SRSS 수평선, `mm/s RMS` 모드 장치별 SRSS 한계선, 창함수 보정계수 문구, 수식(`formula`), 회전부품 고조파 후보를 제공한다.
- 다중 패킷 Welch PSD: 평균 범위 패킷을 목표 구간 수까지 세그먼트 수 가중 누적 평균하고 합성 SRSS·초과 판정·연산 단계·경고를 산출한다.
- 속도 RMS 시간 이력(`velocity_history`)과 분석 데이터 ZIP(`export_zip`: CSV 4종 + `analysis_settings.json`)을 생성한다.

패킷 구조 규약:
- `packet = {축: Wave, "_meta": {...}}` (축 키는 `PIEZO` 또는 `X`/`Y`/`Z`).
- `packets` 목록은 화면 목록 순서(0 = 최신)를 유지하며, 평균 범위는 현재 `index`에서 과거(뒤쪽)로 채우고 모자라면 최근(앞쪽)으로 보충한다.

주요 연동 대상:
- `app.vibration_service`, `app.signal_proc`, `app.mems`, `app.limits`, `app.decode`, `app.view_pack`, NumPy.
"""

from __future__ import annotations

import csv
import io
import json
import math
import zipfile
from dataclasses import dataclass
from datetime import datetime
from typing import Any, Callable

import numpy as np

from app import limits, mems, signal_proc as sp
from app.decode import decode_vibration_hex
from app.view_pack import pack_pair

G0 = sp.G0
SRSS_MISSING = "SRSS: 완전한 XYZ 데이터 없음"
PIEZO_RAW_UNITS = ("자동 (g/mg/µg)", "Count", "mV", "g", "mg", "µg")
PIEZO_FFT_UNITS = ("자동 (g RMS)", "Count Peak", "mV Peak", "g Peak", "g RMS", "mm/s RMS")
PIEZO_WINDOWS = ("Blackman", "Hann", "Hamming", "Rectangular")
ADXL_RAW_UNITS = ("자동 (g/mg/µg)", "Count", "g", "mg", "µg")
ADXL_FFT_UNITS = ("자동 (g RMS)", "Count Peak", "g Peak", "g RMS", "mm/s RMS")
AVG_COUNTS = ("2", "4", "8", "16", "32", "64", "128", "전체")

LimitLookup = Callable[[str], float]


@dataclass
class Wave:
    """디코딩된 단일 축 진동 파형 컨테이너(원시 Count 배열, 샘플링 주파수 Hz, 수신 시각, 패킷 ID)."""

    raw: np.ndarray
    fs: float
    received_at: str = ""
    packet_id: int | None = None


# ---------------------------------------------------------------- 공통 헬퍼
def _flag(value: Any, default: bool = False) -> bool:
    """옵션 값을 불리언으로 정규화한다(`'0'`, `'false'`, `'off'`, `'no'`, `''`는 False)."""
    if value is None:
        return default
    if isinstance(value, bool):
        return value
    return str(value).strip().lower() not in {"0", "false", "off", "no", ""}


def _num(value: Any, default: float) -> float:
    """옵션 값을 유한한 `float`로 파싱한다(변환 실패·비유한 시 `default`)."""
    try:
        n = float(value)
    except (TypeError, ValueError):
        return float(default)
    return n if np.isfinite(n) else float(default)


def filter_kwargs(filters: dict[str, Any] | None, kind: str) -> dict[str, Any]:
    """필터 칸 → spectral_filter 인자. LPF '자동 Fs/2'(auto)면 lp_cutoff=None(전 대역 통과)."""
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
    """FFT 창 길이 N 옵션을 파싱한다(`'전체'`/`'0'` -> `None`, 2 미만이면 `ValueError`)."""
    text = str(value or "전체").strip()
    if text in {"", "전체", "0"}:
        return None
    count = int(float(text))
    if count < 2:
        raise ValueError("FFT Window N은 2 이상이어야 합니다")
    return count


def _window_name(value: Any) -> str:
    """FFT 창함수 이름을 허용 목록(`sp.FFT_WINDOWS`) 기준으로 정규화한다(기본 `Blackman`)."""
    name = str(value or "Blackman").strip()
    return name if name in sp.FFT_WINDOWS else "Blackman"


def _scaled_unit(values: list[np.ndarray], suffix: str) -> tuple[float, str]:
    """가속도(`g`) 배열들의 최대 진폭에 따라 `µg`/`mg`/`g` 자동 스케일 계수와 단위 라벨을 반환한다."""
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


def _correction(options: dict[str, Any]) -> dict[str, Any]:
    """ADXL 옵션에서 검증된 MEMS 주파수·감도 보정 설정 딕셔너리를 반환한다."""
    return mems.validate_mems_correction((options.get("adxl") or {}).get("correction"))


def _window_correction(options: dict[str, Any], sensor: str) -> str:
    """센서별 옵션에서 창함수 보정 모드(`보정 없음`/`진폭 보정`/`에너지 보정`)를 읽어 반환한다."""
    block = options["piezo"] if sensor == "PIEZO" else options["adxl"]
    return sp.window_correction_mode(block.get("window_correction"))


def _factor_text(labels: list[str]) -> str:
    """축별 창 보정계수 문구 목록에서 중복을 제거해 `' / '`로 이어 붙인다."""
    unique: list[str] = []
    for label in labels:
        if label and label not in unique:
            unique.append(label)
    return " / ".join(unique) if unique else "보정계수: 데이터 대기"


def piezo_units(piezo: dict[str, Any]) -> tuple[str, str]:
    """PIEZO 옵션에서 유효한 `(raw_unit, fft_unit)` 쌍을 반환한다."""
    raw = piezo.get("raw_unit") if piezo.get("raw_unit") in PIEZO_RAW_UNITS else PIEZO_RAW_UNITS[0]
    fft = piezo.get("fft_unit") if piezo.get("fft_unit") in PIEZO_FFT_UNITS else PIEZO_FFT_UNITS[0]
    return raw, fft


def _axes_of(sensor: str) -> tuple[str, ...]:
    """센서 타입별 축 키 목록(`('PIEZO',)` 또는 `('X', 'Y', 'Z')`)을 반환한다."""
    return ("PIEZO",) if sensor == "PIEZO" else ("X", "Y", "Z")


def _wave(packet: dict[str, Any], axis: str) -> Wave | None:
    """패킷 딕셔너리에서 지정 축의 `Wave` 객체를 안전하게 꺼낸다(없으면 `None`)."""
    item = packet.get(axis) if isinstance(packet, dict) else None
    return item if isinstance(item, Wave) else None


def packet_time(packet: dict[str, Any]) -> str:
    """패킷 메타데이터의 대표 수신 시각 문자열을 반환한다."""
    meta = packet.get("_meta") or {}
    return str(meta.get("received_at") or "")


def packet_no(packet: dict[str, Any], default: int) -> str:
    """패킷 메타데이터의 순번(`no`) 문자열을 반환한다(없으면 `default`)."""
    meta = packet.get("_meta") or {}
    return str(meta.get("no") or default)


# ---------------------------------------------------------------- 패킷 만들기
def packet_from_frames(sensor: str, frames: list[dict[str, Any]], received_at: str = "") -> dict[str, Any]:
    """수신 모니터 프레임(HEX) 목록 → 패킷."""
    packet: dict[str, Any] = {"_meta": {"received_at": received_at}}
    for frame in frames:
        axis = str(frame.get("axis") or ("PIEZO" if sensor == "PIEZO" else "X")).strip().upper()
        if sensor == "PIEZO":
            axis = "PIEZO"
        sr_code = frame.get("sampleRateCode") if "sampleRateCode" in frame else frame.get("sample_rate")
        scount = frame.get("sampleCount") if "sampleCount" in frame else frame.get("sample_count")
        hx = frame.get("sensorDataHex") if "sensorDataHex" in frame else frame.get("sensor_data_hex")
        new_proto = bool(frame.get("newProtocol", True))
        samples, fs = decode_vibration_hex(sensor, str(hx or ""), sr_code, num_samples=scount, new_protocol=new_proto)
        packet[axis] = Wave(samples, float(fs), received_at)
    return packet


def packet_from_rows(sensor: str, rows: list[dict[str, Any]], no: int | None = None) -> dict[str, Any]:
    """DB packet 행(한 패킷 또는 X/Y/Z 한 세트) → 패킷. 시각은 X축(또는 첫 행) 수신 시각."""
    packet: dict[str, Any] = {"_meta": {"received_at": "", "no": no, "ids": []}}
    for r in rows:
        axis = "PIEZO" if sensor == "PIEZO" else str(r.get("axis") or "X").strip().upper()
        samples, fs = decode_vibration_hex(
            sensor,
            str(r.get("sensor_data_hex") or ""),
            r.get("sample_rate"),
            num_samples=r.get("sample_count"),
            new_protocol=bool(r.get("acq_status")) if sensor == "PIEZO" else True,
        )
        stamp = _iso(r.get("received_at"))
        packet[axis] = Wave(samples, float(fs), stamp, int(r["id"]) if r.get("id") is not None else None)
        packet["_meta"]["ids"].append(int(r["id"]) if r.get("id") is not None else None)
    first = _wave(packet, "X") or _wave(packet, "PIEZO") or next((v for v in packet.values() if isinstance(v, Wave)), None)
    if first is not None:
        packet["_meta"]["received_at"] = first.received_at
    return packet


def _iso(value: Any) -> str:
    """`datetime` 또는 시각 값을 공백 구분 ISO 문자열로 변환한다."""
    if value is None:
        return ""
    if isinstance(value, datetime):
        return value.isoformat(sep=" ")
    return str(value)


# ---------------------------------------------------------------- 평균 범위
def avg_window(packets: list[dict[str, Any]], index: int, options: dict[str, Any]) -> tuple[list[dict[str, Any]], int, str]:
    """FFT 평균·PSD에 쓸 패킷 (chosen, 요청 개수, 안내 문구). 목록 맨 앞은 늘 지금 패킷."""
    packets = list(packets or [])
    if not packets:
        return [], 0, ""
    index = max(0, min(len(packets) - 1, int(index)))
    if not _flag(options.get("fft_avg")):
        return [packets[index]], 1, ""
    choice = str(options.get("fft_avg_count") or "16").strip()
    amount = len(packets) if choice == "전체" else int(float(choice))
    if amount < 1:
        raise ValueError("FFT 평균 개수는 1 이상이어야 합니다")
    # 현재 패킷(index)부터 뒤쪽(과거)으로 최대 amount개를 모으고, 모자라면 앞쪽(최근)에서 보충한다.
    forward = packets[index:index + amount]
    start = max(0, index - (amount - len(forward)))
    backward = packets[start:index]
    note = ""
    if backward:
        note = f"목록 끝: 최근 쪽 {len(backward)}개 포함 ({start + 1}~{start + len(backward) + len(forward)}번)"
    return forward + backward, amount, note


# ---------------------------------------------------------------- ADXL 단위 환산
def _adxl_converted(freq: np.ndarray, amp: np.ndarray, options: dict[str, Any]) -> tuple[np.ndarray, np.ndarray]:
    """Count Peak → 최종 FFT 단위(자동은 g RMS까지). 감도 보정 + 주파수 보정 + mm/s 변환."""
    adxl = options["adxl"]
    fft_mode = adxl.get("fft_unit") if adxl.get("fft_unit") in ADXL_FFT_UNITS else ADXL_FFT_UNITS[0]
    g_per_lsb = _num(adxl.get("g_per_lsb"), mems.MEMS_DEFAULT_G_PER_LSB)
    values = np.asarray(amp, dtype=np.float64)
    # 1) Count -> g 스케일 및 Peak -> RMS(÷√2) 변환
    if fft_mode != "Count Peak":
        values = values * g_per_lsb
    if fft_mode not in ("Count Peak", "g Peak"):
        values = values / np.sqrt(2.0)
    # 2) MEMS 3구간 감도 보정(Count 제외) 및 주파수 클럭 나눗셈 보정
    shown_f, shown_a = mems.corrected_mems_fft(freq, values, _correction(options), apply_sensitivity=fft_mode != "Count Peak")
    # 3) 속도 RMS(mm/s) 모드: 주파수 영역 적분 v = a * G0 / (2πf) (DC=0)
    if fft_mode == "mm/s RMS":
        vel = np.zeros_like(shown_a, dtype=np.float64)
        pos = shown_f > 0
        vel[pos] = shown_a[pos] * G0 / (2.0 * np.pi * shown_f[pos])
        shown_a = vel
    return np.asarray(shown_f, dtype=np.float64), np.asarray(shown_a, dtype=np.float64)


# ---------------------------------------------------------------- FFT Linear Averaging
def _average(sensor: str, packets: list[dict[str, Any]], index: int, options: dict[str, Any]) -> tuple[dict[str, Any], str, str, str]:
    """(축별 평균 결과, 상태 문구, 정보 칩, 계산식 한 줄). 평균 OFF면 빈 결과."""
    if not _flag(options.get("fft_avg")):
        return {}, "", "", ""
    chosen, amount, fill_note = avg_window(packets, index, options)
    piezo = options["piezo"]
    adxl = options["adxl"]
    result: dict[str, Any] = {}
    messages, chips = [], []
    for axis in _axes_of(sensor):
        ref_f = ref_shape = summed = summed_conv = disp_f = None
        accepted = skipped = mismatch = failed = missing = 0
        for packet in chosen:
            w = _wave(packet, axis)
            if w is None:
                skipped += 1
                missing += 1
                continue
            try:
                raw, fs = w.raw, w.fs
                if raw.size < 2 or fs <= 0:
                    raise ValueError("샘플 부족")
                if sensor == "PIEZO":
                    src = sp.spectral_filter(raw - np.mean(raw), fs, **filter_kwargs(piezo.get("filters"), "FFT"))
                    window = piezo.get("window") if piezo.get("window") in PIEZO_WINDOWS else "Blackman"
                    freq, amp = sp.fft_peak(src, fs, window, _window_n(piezo.get("window_n")), correction=_window_correction(options, "PIEZO"))
                    conv_f, conv_a = freq, amp
                else:
                    src = sp.spectral_filter(raw, fs, **filter_kwargs(adxl.get("filters"), "FFT"))
                    count = _window_n(adxl.get("window_n"))
                    if count is not None and count > raw.size:
                        raise ValueError("FFT Window N이 패킷 샘플 수보다 큼")
                    freq, amp = sp.fft_peak(src, fs, _window_name(adxl.get("window")), count, _num(adxl.get("beta"), 8.6),
                                            correction=_window_correction(options, "ADXL"))
                    conv_f, conv_a = _adxl_converted(freq, amp, options)
                # 첫 유효 패킷의 (Fs, N, 주파수축)을 기준으로 삼고 불일치 패킷은 평균에서 제외한다.
                if ref_f is None:
                    ref_f, ref_shape = freq, (fs, raw.size)
                    summed, summed_conv, disp_f = np.zeros_like(amp), np.zeros_like(conv_a), conv_f
                if (ref_shape != (fs, raw.size) or freq.shape != ref_f.shape or not np.array_equal(freq, ref_f)
                        or not np.array_equal(conv_f, disp_f)):
                    skipped += 1
                    mismatch += 1
                    continue
                summed += amp
                summed_conv += conv_a
                accepted += 1
            except (ValueError, TypeError, OverflowError):
                skipped += 1
                failed += 1
        if accepted:
            if sensor == "ADXL":
                result[axis] = (ref_f, summed / accepted, accepted, disp_f, summed_conv / accepted)
            else:
                result[axis] = (ref_f, summed / accepted, accepted)
        note = f"{axis}: {accepted}/{len(chosen)}회"
        if skipped:
            reasons = []
            if mismatch:
                base = f"{ref_shape[0]:g} Hz·{ref_shape[1]}점" if ref_shape else "지금 패킷"
                reasons.append(f"Fs·N이 기준({base})과 다름 {mismatch}")
            if failed:
                reasons.append(f"디코드·창 N 오류 {failed}")
            if missing:
                reasons.append(f"축 없음 {missing}")
            note += f" (제외 {skipped}: {', '.join(reasons)})"
            chips.append(f"{axis} {accepted}/{len(chosen)}" + (f", Fs·N 다름 {mismatch} 제외" if mismatch else f", {skipped} 제외"))
        messages.append(note)
    trailing = "" if len(chosen) == amount else f" | 목록 전체가 {len(chosen)}개라 요청 {amount}회 중 {len(chosen)}회 사용"
    if fill_note:
        trailing += " | " + fill_note
    formula = ("Linear Averaging: A_avg(f_k) = [A₁(f_k)+...+Aₘ(f_k)]/M | M=실제 유효 패킷 수 | "
               + " / ".join(f"{axis} M={item[2]}" for axis, item in result.items())
               + " | 각 패킷 필터·FFT·단위 환산·보정 완료 후 평균 (원본 변경 없음)")
    chip = ("FFT 평균 " + " · ".join(chips)) if chips else f"FFT 평균 {len(chosen)}개"
    return result, " | ".join(messages) + trailing, chip, formula


# ---------------------------------------------------------------- PIEZO 곡선
def _piezo_curves(packet: dict[str, Any], averaged: dict[str, Any], options: dict[str, Any]) -> dict[str, Any]:
    """PIEZO 단일 축 패킷의 시간 파형(RAW)과 단측 FFT 스펙트럼·단위 환산·수식 문구를 계산한다."""
    piezo = options["piezo"]
    w = _wave(packet, "PIEZO")
    if w is None or w.raw.size < 2 or w.fs <= 0:
        raise ValueError("PIEZO 샘플이 부족합니다")
    raw, fs = w.raw, w.fs
    vmax, amax, sens = _num(piezo.get("vmax"), 3.89), _num(piezo.get("amax"), 4096), _num(piezo.get("sensitivity"), 100)
    if not all(np.isfinite(x) and x > 0 for x in (vmax, amax, sens)):
        raise ValueError("Vmax/Amax/센서 감도는 유효한 양수여야 합니다")
    # K = 1000 * Vmax / Amax [mV/Count], g_per_count = K / sensitivity [g/Count]
    scale = 1000.0 * vmax / amax
    centered = raw - np.mean(raw)
    filtered = sp.spectral_filter(centered, fs, **filter_kwargs(piezo.get("filters"), "RAW"))
    fft_src = sp.spectral_filter(centered, fs, **filter_kwargs(piezo.get("filters"), "FFT"))
    window = piezo.get("window") if piezo.get("window") in PIEZO_WINDOWS else "Blackman"
    count = _window_n(piezo.get("window_n"))
    if count is not None and count > raw.size:
        raise ValueError(f"Window N={count} > 실제 샘플 {raw.size}")
    corr_mode = _window_correction(options, "PIEZO")
    freq, peak = sp.fft_peak(fft_src, fs, window, count, correction=corr_mode)
    factor = sp.window_correction_label(sp.fft_window(count or raw.size, window), corr_mode)
    if averaged and "PIEZO" in averaged:
        freq, peak, _used = averaged["PIEZO"]
    raw_mode, fft_mode = piezo_units(piezo)
    g_per_count = scale / sens
    total = float(np.std(raw * g_per_count))
    if raw_mode.startswith("자동"):
        raw_factor, raw_unit = _scaled_unit([filtered * g_per_count], "")
        raw_factor *= g_per_count
        raw_text = f"(C−mean)×K/감도 ×{raw_factor / g_per_count:g} [{raw_unit}]"
    else:
        raw_factor, raw_unit, raw_text = {
            "Count": (1.0, "Count", "C−mean"),
            "mV": (scale, "mV", "(C−mean)×K"),
            "g": (g_per_count, "g", "(C−mean)×K/감도"),
            "mg": (g_per_count * 1e3, "mg", "(C−mean)×K/감도×1000"),
            "µg": (g_per_count * 1e6, "µg", "(C−mean)×K/감도×1e6"),
        }[raw_mode]
    # FFT Peak -> g RMS 환산 후 선택 단위(자동/mm/s RMS/고정 단위)로 변환한다.
    grms = peak * g_per_count / np.sqrt(2.0)
    if fft_mode.startswith("자동"):
        fft_factor, fft_label = _scaled_unit([grms[1:]], " RMS")
        spectrum = grms * fft_factor
        fft_text = f"Count Peak×K/(감도×√2) ×{fft_factor:g} [{fft_label}]"
    elif fft_mode == "mm/s RMS":
        spectrum = np.zeros_like(grms)
        pos = freq > 0
        spectrum[pos] = grms[pos] * G0 / (2 * np.pi * freq[pos])
        fft_label, fft_text = "mm/s RMS", "g RMS×9806.65/(2πf), f>0"
    else:
        unit_scale, fft_label, fft_text = {
            "Count Peak": (1.0, "Count Peak", "Count Peak"),
            "mV Peak": (scale, "mV Peak", "Count Peak×K"),
            "g Peak": (g_per_count, "g Peak", "Count Peak×K/감도"),
            "g RMS": (g_per_count / np.sqrt(2.0), "g RMS", "Count Peak×K/(감도×√2)"),
        }[fft_mode]
        spectrum = peak * unit_scale
    detail = (f"K=1000×{vmax:g}/{amax:g}={scale:.6g} mV/Count | 전체 AC g RMS={total:.6g} | RAW={raw_text} | FFT={fft_text}"
              + (" | 자동: 최댓값 1 미만 mg, 0.001 미만 µg" if raw_mode.startswith("자동") or fft_mode.startswith("자동") else ""))
    peak_note = ""
    if spectrum.size > 1:
        at = 1 + int(np.argmax(spectrum[1:]))
        peak_note = f" | peak {freq[at]:.2f} Hz / {spectrum[at]:.6g} {fft_label}"
    t_ms = np.arange(raw.size, dtype=np.float64) / fs * 1000.0
    return {
        "kind": "waveform",
        "sensorType": "PIEZO",
        "x_label": "Time (ms)",
        "y_label": f"PIEZO {raw_unit}",
        "fft_x_label": "Frequency (kHz)",
        "fft_label": fft_label,
        "_series": {"PIEZO": (t_ms, filtered * raw_factor)},
        "_fft": {"PIEZO": (freq / 1000.0, spectrum)},
        "_spectra": {},
        "info": f"PIEZO N={raw.size} Fs={fs:g} Vmax={vmax:g} Amax={amax:g} 감도={sens:g} mV/g{peak_note}",
        "formula": detail + f" | {_filter_text(piezo.get('filters'))} | FFT Window={window} N={count or '전체'} 보정={corr_mode} | 미리보기 전용, 원본 유지",
        "rotation": "",
        "window_correction": corr_mode,
        "window_factor": factor,
    }


def _filter_text(filters: dict[str, Any] | None) -> str:
    """활성화된 필터(HPF/LPF/Notch)와 적용 단계(RAW/FFT)를 요약 문자열로 조합한다."""
    active = []
    for name, spec in (filters or {}).items():
        if not isinstance(spec, dict) or not (_flag(spec.get("raw")) or _flag(spec.get("fft"))):
            continue
        marks = [m for m, k in (("RAW", "raw"), ("FFT", "fft")) if _flag(spec.get(k))]
        if name == "LPF" and _flag(spec.get("auto")):
            label = "LPF(자동 Fs/2→우회)"
        elif name == "Notch":
            label = f"Notch {_num(spec.get('freq'), 975):g}Hz±{_num(spec.get('extra'), 20):g}"
        else:
            label = f"{name} {_num(spec.get('freq'), 0):g}Hz/{int(_num(spec.get('extra'), 4))}차"
        active.append(f"{label} {'+'.join(marks)}")
    return "필터=" + (", ".join(active) if active else "OFF")


# ---------------------------------------------------------------- ADXL 곡선
def _line_samples(freq_khz: np.ndarray, level: float, limit: int = 256) -> tuple[list[float], list[float]]:
    """SRSS·한계 수평선 표시용으로 주파수 축을 최대 `limit`점으로 샘플링한 `(f, [level, ...])` 쌍을 만든다."""
    freq = np.asarray(freq_khz, dtype=np.float64)
    if freq.size == 0 or not np.isfinite(level):
        return [], []
    step = max(1, int(np.ceil(freq.size / float(limit))))
    index = np.arange(0, freq.size, step)
    if int(index[-1]) != freq.size - 1:
        index = np.append(index, freq.size - 1)
    return [float(v) for v in freq[index]], [float(level)] * int(index.size)


def _srss_from_packets(packets: list[dict[str, Any]], index: int, options: dict[str, Any]) -> tuple[list[float], Any, int, bool]:
    """패킷별 SRSS 스칼라. 평균은 스칼라 평균(평균 스펙트럼으로 SRSS를 내지 않는다)."""
    adxl = options["adxl"]
    fft_mode = adxl.get("fft_unit") if adxl.get("fft_unit") in ADXL_FFT_UNITS else ADXL_FFT_UNITS[0]
    window = _window_name(adxl.get("window"))
    beta = _num(adxl.get("beta"), 8.6)
    count = _window_n(adxl.get("window_n"))
    correction = _correction(options)
    srss_mode = _window_correction(options, "ADXL")
    g_per_lsb = _num(adxl.get("g_per_lsb"), mems.MEMS_DEFAULT_G_PER_LSB)
    if not packets:
        return [], None, 0, False
    chosen = avg_window(packets, index, options)[0]
    levels: list[float] = []
    reference = line_freq = None
    for packet in chosen:
        try:
            if any(_wave(packet, a) is None for a in ("X", "Y", "Z")):
                continue
            powers, signature, current_f = [], None, None
            for axis in ("X", "Y", "Z"):
                w = _wave(packet, axis)
                raw, fs = w.raw, w.fs
                nn = int(raw.size if count is None else count)
                if nn < 2 or nn > int(raw.size) or fs <= 0:
                    raise ValueError("SRSS N")
                sig = (float(fs), int(raw.size), nn)
                if signature is not None and sig != signature:
                    raise ValueError("SRSS XYZ mismatch")
                signature = sig
                src = sp.spectral_filter(raw, fs, **filter_kwargs(adxl.get("filters"), "FFT"))
                freq, pk = sp.fft_peak(src, fs, window, count, beta)
                cf, cp = mems.corrected_mems_fft(freq, pk * (1.0 if fft_mode == "Count Peak" else g_per_lsb), correction,
                                                 apply_sensitivity=fft_mode != "Count Peak")
                if current_f is not None and (cf.shape != current_f.shape or not np.array_equal(cf, current_f)):
                    raise ValueError("SRSS bins")
                current_f = cf
                if fft_mode == "mm/s RMS":
                    vel = np.zeros_like(cp)
                    pos = cf > 0
                    vel[pos] = cp[pos] * G0 / (2.0 * np.pi * cf[pos])
                    cp = vel
                aw = sp.fft_window(nn, window, beta)
                powers.append(sp.srss_axis_power(cp, nn, aw) * sp.srss_window_ratio(aw, srss_mode) ** 2)
            if reference is not None and signature != reference:
                continue
            reference = signature
            line_freq = current_f
            levels.append(float(np.sqrt(float(np.sum(powers)))))
        except (ValueError, TypeError, OverflowError):
            continue
    return levels, line_freq, len(chosen), _flag(options.get("fft_avg"))


def _adxl_srss(packets: list[dict[str, Any]], index: int, options: dict[str, Any], fft_mode: str, auto_gain: float, fft_label: str) -> dict[str, Any]:
    """패킷별 SRSS 스칼라 목록의 평균값으로 차트 수평선 트레이스와 상태 문구를 구성한다."""
    try:
        levels, line_freq, searched, averaging = _srss_from_packets(packets, index, options)
    except (ValueError, TypeError, OverflowError):
        levels, line_freq, searched, averaging = [], None, 0, False
    if not levels or line_freq is None or np.asarray(line_freq).size == 0:
        return {"ok": False, "text": SRSS_MISSING, "unit": "", "level": None, "f": [], "y": []}
    level = float(np.mean(levels))
    if str(fft_mode).startswith("자동"):
        level *= auto_gain
        unit = fft_label
    elif fft_mode == "Count Peak":
        unit = "Count RMS"
    elif fft_mode == "mm/s RMS":
        unit = "mm/s RMS"
    else:
        unit = "g RMS"
    if not np.isfinite(level):
        return {"ok": False, "text": SRSS_MISSING, "unit": "", "level": None, "f": [], "y": []}
    text = f"SRSS = {level:.6g} {unit}"
    if averaging:
        text += f" | 평균 {len(levels)}/{searched}회"
    text += " | SRSS " + sp.srss_mode_text(_window_correction(options, "ADXL"))
    lf, ly = _line_samples(np.asarray(line_freq, dtype=np.float64) / 1000.0, level)
    return {"ok": True, "text": text, "unit": unit, "level": level, "f": lf, "y": ly}


def _adxl_curves(packet: dict[str, Any], averaged: dict[str, Any], options: dict[str, Any], packets: list[dict[str, Any]],
                 index: int, device: str, limit_for: LimitLookup) -> dict[str, Any]:
    """ADXL(MEMS) 3축 세트의 RAW/FFT 곡선, 3축 합성 `gN`, SRSS 수평선, 장치 한계선, 회전 고조파 후보를 계산한다."""
    adxl = options["adxl"]
    g_per_lsb = _num(adxl.get("g_per_lsb"), mems.MEMS_DEFAULT_G_PER_LSB)
    if not 0 < g_per_lsb <= 10:
        raise ValueError("1 LSB당 g는 0보다 크고 10 이하여야 합니다")
    lsb = 1.0 / g_per_lsb
    correction = _correction(options)
    raw_mode = adxl.get("raw_unit") if adxl.get("raw_unit") in ADXL_RAW_UNITS else ADXL_RAW_UNITS[0]
    fft_mode = adxl.get("fft_unit") if adxl.get("fft_unit") in ADXL_FFT_UNITS else ADXL_FFT_UNITS[0]
    window = _window_name(adxl.get("window"))
    beta = _num(adxl.get("beta"), 8.6)
    count = _window_n(adxl.get("window_n"))
    corr_mode = _window_correction(options, "ADXL")
    enabled = adxl.get("axes") or {}
    factor_labels, raws, ffts, summaries = [], [], [], []
    spectra: dict[str, tuple[np.ndarray, np.ndarray]] = {}
    # 1) 활성화된 X/Y/Z 각 축의 RAW 필터링 파형과 단측 FFT 스펙트럼을 계산한다.
    for axis in ("X", "Y", "Z"):
        w = _wave(packet, axis)
        if w is None or not _flag(enabled.get(axis), True):
            continue
        raw, fs = w.raw, w.fs
        if raw.size < 2 or fs <= 0:
            raise ValueError(f"ADXL {axis} 샘플이 부족합니다")
        if count is not None and count > raw.size:
            raise ValueError(f"Window N={count} > 실제 샘플 {raw.size}")
        wave = sp.spectral_filter(raw, fs, **filter_kwargs(adxl.get("filters"), "RAW"))
        src = sp.spectral_filter(raw, fs, **filter_kwargs(adxl.get("filters"), "FFT"))
        freq, amp = sp.fft_peak(src, fs, window, count, beta, correction=corr_mode)
        factor_labels.append(sp.window_correction_label(sp.fft_window(count or raw.size, window, beta), corr_mode))
        if averaged and axis in averaged:
            freq, amp = averaged[axis][0], averaged[axis][1]
        spectra[axis] = (freq, amp)
        summaries.append(f"{axis} AC g RMS={float(np.std(raw / lsb)):.6g}")
        raws.append((axis, wave, fs))
        ffts.append((axis, freq, amp))
    # 2) 자동 단위 스케일(µg/mg/g) 결정 및 축별 최종 단위 변환 적용
    if raw_mode.startswith("자동"):
        raw_scale, raw_label = _scaled_unit([v / lsb for _a, v, _f in raws], "")
        raw_scale /= lsb
    else:
        raw_scale, raw_label = {"Count": (1.0, "Count"), "g": (1.0 / lsb, "g"), "mg": (1000.0 / lsb, "mg"), "µg": (1e6 / lsb, "µg")}[raw_mode]
    if fft_mode.startswith("자동"):
        fft_scale, fft_label = _scaled_unit([amp / lsb / np.sqrt(2.0) for _a, _f, amp in ffts], " RMS")
        auto_gain = float(fft_scale)
    else:
        fft_label = fft_mode
        auto_gain = 1.0
    series, fft, peaks = {}, {}, []
    for axis, wave, fs in raws:
        series[axis] = (np.arange(wave.size, dtype=np.float64) / fs * 1000.0, wave * raw_scale)
    for axis, freq, amp in ffts:
        if averaged and axis in averaged and len(averaged[axis]) >= 5:
            _cf, _ca, _used, shown_f, shown_a = averaged[axis]
        else:
            shown_f, shown_a = _adxl_converted(freq, amp, options)
        shown_a = np.asarray(shown_a, dtype=np.float64) * auto_gain
        fft[axis] = (np.asarray(shown_f, dtype=np.float64) / 1000.0, shown_a)
        if shown_a.size > 1:
            at = 1 + int(np.argmax(shown_a[1:]))
            peaks.append(f"{axis} {shown_f[at]:.2f} Hz / {shown_a[at]:.6g} {fft_label}")
    formula = (
        f"RAW {raw_label} | FFT {fft_label} | 1 LSB={g_per_lsb:.8g} g | Window={window} N={count or '전체'}"
        + (f" β={beta:g}" if window == "Kaiser" else "")
        + f" | FFT Window 보정={corr_mode} | {_filter_text(adxl.get('filters'))} | "
        f"주파수 보정={'ON ÷' + format(correction['frequency_divisor'], 'g') if correction['frequency_enabled'] else 'OFF'} "
        f"감도 보정={'ON' if correction['sensitivity_enabled'] else 'OFF'} | AC g RMS=std(Count/LSB) | "
        + ("속도 RMS[mm/s]=보정 g RMS×9806.65/(2πf), f>0. RAW는 가속도 유지 | " if fft_mode == "mm/s RMS" else "")
        + "미리보기 전용"
    )
    # 3) 회전부품 고조파 후보, SRSS 스칼라 수평선, 3축 합성 gN 곡선, mm/s 한계선을 구성한다.
    rotation = _rotation(spectra, options)
    srss = (_adxl_srss(packets or [packet], index, options, fft_mode, auto_gain, fft_label)
            if _flag(enabled.get("SRSS"), True) else {"ok": False, "text": "SRSS 표시 꺼짐", "unit": "", "level": None, "f": [], "y": []})
    gn: dict[str, Any] = {"ok": False, "f": [], "y": []}
    if _flag(enabled.get("gN"), True):
        rows, gn_hz = [], None
        chosen = avg_window(packets, index, options)[0] if (_flag(options.get("fft_avg")) and packets) else [packet]
        for item in chosen:
            if any(_wave(item, n) is None for n in ("X", "Y", "Z")):
                continue
            try:
                pieces, base = [], None
                for name in ("X", "Y", "Z"):
                    w = _wave(item, name)
                    f_, a_ = sp.fft_peak(sp.spectral_filter(w.raw, w.fs, **filter_kwargs(adxl.get("filters"), "FFT")),
                                         w.fs, window, count, beta, correction=corr_mode)
                    cf, ca = _adxl_converted(f_, a_, options)
                    if base is None:
                        base = cf
                    elif not np.array_equal(base, cf):
                        raise ValueError("gN bins")
                    pieces.append(ca)
                # 각 패킷의 3축 합성 스펙트럼 gN(f) = √(X(f)² + Y(f)² + Z(f)²)를 구한 뒤 패킷 평균한다.
                rows.append(np.sqrt(sum(np.square(p) for p in pieces)))
                gn_hz = base
            except (ValueError, TypeError, OverflowError):
                continue
        if rows and gn_hz is not None:
            gn = {"ok": True, "_f": np.asarray(gn_hz) / 1000.0, "_y": np.mean(np.vstack(rows), axis=0) * auto_gain,
                  "text": "XYZ 합성 gN = √(X²+Y²+Z²)" + (f" | 평균 {len(rows)}개" if len(rows) > 1 else "")}
    srss_limit: dict[str, Any] = {"ok": False, "f": [], "y": [], "value": None, "text": "", "device": device}
    limit_value = limit_for(device)
    srss_limit["value"] = limit_value
    if fft_mode == "mm/s RMS" and fft:
        freq_khz = next(iter(fft.values()))[0]
        lf, ly = _line_samples(freq_khz, limit_value)
        srss_limit.update(ok=True, text=f"SRSS 한계 {limit_value:.6g} mm/s RMS", f=lf, y=ly)
    return {
        "kind": "waveform",
        "sensorType": "ADXL",
        "x_label": "Time (ms)",
        "y_label": "ADXL " + raw_label,
        "fft_x_label": "Frequency (kHz)",
        "fft_label": fft_label,
        "_series": series,
        "_fft": fft,
        "srss": srss,
        "gn": gn,
        "srss_limit": srss_limit,
        "info": " | ".join(summaries + peaks) if summaries else "표시할 축 없음",
        "formula": formula,
        "rotation": rotation,
        "window_correction": corr_mode,
        "window_factor": _factor_text(factor_labels),
    }


def _rotation(spectra: dict[str, tuple[np.ndarray, np.ndarray]], options: dict[str, Any]) -> str:
    """선택 축 스펙트럼과 입력 RPM으로 회전부품(블레이드·기어 등) 고조파 후보 안내 문구를 생성한다."""
    adxl = options["adxl"]
    axis = str(adxl.get("rot_axis") or "X")
    data = spectra.get(axis)
    if not data:
        return f"{axis} 축 FFT 데이터가 없습니다"
    freq, amp = data
    rpm = _num(adxl.get("rpm"), 1800)
    if rpm <= 0:
        return "RPM은 양수여야 합니다"
    try:
        candidates = sp.rotating_candidates(freq, amp, rpm)
    except Exception as exc:  # noqa: BLE001 - 후보 추정 실패는 문구로만 알린다
        return f"회전부품 추정 오류: {exc}"
    kind = str(adxl.get("rot_type") or "미지정")
    if not candidates:
        return f"[{kind} / {axis} / {rpm:g} RPM] 일치하는 후보가 없습니다"
    text = " | ".join(f"{cnt}개 ({hz:.2f} Hz, 일치 {len(m)}개, 점수 {score:.3f})" for score, cnt, hz, m in candidates)
    return f"[{kind} / {axis} / {rpm:g} RPM] 후보: {text} ※ 차수 일치 후보이며 부품 수 확정이 아닙니다"


# ---------------------------------------------------------------- PSD (Welch)
PSD_SEGMENTS = sp.PSD_SEGMENTS


def psd_settings(options: dict[str, Any]) -> dict[str, Any]:
    """옵션의 `psd` 블록(세그먼트 N, Overlap %, 평균 목표 구간 수)을 검증·정규화한다."""
    psd = options.get("psd") or {}
    seg_text = str(psd.get("segment") or "전체").strip()
    if seg_text not in PSD_SEGMENTS:
        raise ValueError(f"PSD 구간 N은 {', '.join(PSD_SEGMENTS)} 중 하나여야 합니다.")
    overlap = _num(psd.get("overlap"), 50)
    if not 0 <= overlap < 100:
        raise ValueError("Overlap은 0 이상 100 미만이어야 합니다.")
    target_raw = psd.get("target") if psd.get("target") is not None else 30
    try:
        target = int(float(target_raw))
    except (TypeError, ValueError) as exc:
        raise ValueError("PSD 평균 목표 구간에는 1 이상의 정수를 입력해 주세요.") from exc
    if target < 1:
        raise ValueError("PSD 평균 목표 구간에는 1 이상의 정수를 입력해 주세요.")
    return {"segment": None if seg_text == "전체" else int(seg_text), "segment_text": seg_text,
            "overlap": float(overlap), "target": target, "target_text": str(target)}


def base_unit(sensor: str, options: dict[str, Any]) -> str:
    """현재 선택된 FFT 표시 단위에서 PSD 기본 물리 단위(`Count`/`mV`/`g`/`mm/s`)를 결정한다."""
    if sensor == "PIEZO":
        unit = piezo_units(options["piezo"])[1]
        if unit == "mV Peak":
            unit = "mV"
    else:
        unit = options["adxl"].get("fft_unit")
        unit = unit if unit in ADXL_FFT_UNITS else ADXL_FFT_UNITS[0]
    if unit in ("Count", "Count Peak"):
        return "Count"
    if unit == "mV":
        return "mV"
    if unit == "mm/s RMS":
        return "mm/s"
    return "g"


def _psd_window(sensor: str, options: dict[str, Any]) -> tuple[str, float]:
    """PSD 계산에 사용할 `(창함수 이름, Kaiser beta)` 쌍을 센서별 옵션에서 추출한다."""
    if sensor == "PIEZO":
        name = options["piezo"].get("window")
        return (name if name in PIEZO_WINDOWS else "Blackman"), 8.6
    return _window_name(options["adxl"].get("window")), _num(options["adxl"].get("beta"), 8.6)


def axis_psd(sensor: str, w: Wave, options: dict[str, Any], settings: dict[str, Any], unit: str,
             max_segments: int | None = None) -> tuple[np.ndarray, np.ndarray, int, float, int]:
    """축 하나의 PSD(unit²/Hz). (주파수 Hz, 밀도, 쓴 구간 수, Fs, 샘플 수)."""
    raw, fs = w.raw, w.fs
    if raw.size < 2 or fs <= 0:
        raise ValueError("샘플 부족")
    block = options["piezo"] if sensor == "PIEZO" else options["adxl"]
    window, beta = _psd_window(sensor, options)
    # DC 평균 제거 + FFT 필터 적용 후 단일 패킷 Welch PSD(Count²/Hz)를 계산한다.
    src = sp.spectral_filter(raw - np.mean(raw), fs, **filter_kwargs(block.get("filters"), "FFT"))
    freq, power, used = sp.welch_packet_psd(src, fs, window, settings["segment"], settings["overlap"], beta, max_segments=max_segments)
    if sensor == "PIEZO":
        # PIEZO Count -> mV/g 스케일링(전력 밀도이므로 배율의 제곱을 곱함)
        if unit != "Count":
            scale = 1000.0 * _num(block.get("vmax"), 3.89) / _num(block.get("amax"), 4096)
            if unit != "mV":
                scale /= _num(block.get("sensitivity"), 100)
            if not np.isfinite(scale) or scale <= 0:
                raise ValueError("PIEZO 환산 설정 오류")
            power = power * scale ** 2
    else:
        # ADXL Count -> g 스케일 + MEMS 감도/주파수 보정(주파수 축소 시 ∫P(f)df 보존을 위해 frequency_divisor 곱셈)
        if unit != "Count":
            scale = _num(block.get("g_per_lsb"), mems.MEMS_DEFAULT_G_PER_LSB)
            if not np.isfinite(scale) or not 0 < scale <= 10:
                raise ValueError("MEMS 환산 설정 오류")
            power = power * scale ** 2
        config = _correction(options)
        freq, amp = mems.corrected_mems_fft(freq, np.sqrt(power), config, apply_sensitivity=unit != "Count")
        power = amp ** 2
        if config["frequency_enabled"]:
            power = power * config["frequency_divisor"]
    # 가속도 PSD[g²/Hz] -> 속도 PSD[(mm/s)²/Hz] 주파수 영역 적분 (DC 0 Hz는 제외)
    if unit == "mm/s":
        pos = freq > 0
        vel = np.zeros_like(power)
        vel[pos] = power[pos] * (G0 / (2 * np.pi * freq[pos])) ** 2
        power = vel
    return np.asarray(freq, dtype=np.float64), np.asarray(power, dtype=np.float64), int(used), float(fs), int(raw.size)


def _rms(freq: np.ndarray, density: np.ndarray) -> float | None:
    """균일 간격 PSD 밀도 `P(f)`를 주파수 축으로 적분해 전체 RMS `√(ΣP(f)·Δf)`를 계산한다."""
    if len(freq) < 2:
        return None
    return float(np.sqrt(max(0.0, float(np.sum(density)) * float(freq[1] - freq[0]))))


def packet_psd(sensor: str, packets: list[dict[str, Any]], index: int, options: dict[str, Any], device: str,
               limit_for: LimitLookup) -> dict[str, Any]:
    """평균 범위 패킷의 Welch PSD를 목표 구간 수까지 누적 평균(구간 수 가중)."""
    settings = psd_settings(options)
    chosen, amount, fill_note = avg_window(packets, index, options)
    if not chosen:
        raise ValueError("PSD를 계산할 패킷이 없습니다")
    axes = _axes_of(sensor)
    unit = base_unit(sensor, options)
    window, beta = _psd_window(sensor, options)
    target = settings["target"]
    refs: dict[str, tuple[float, int]] = {}
    for axis in axes:
        w = _wave(chosen[0], axis)
        if w is not None:
            refs[axis] = (float(w.fs), int(w.raw.size))
            if settings["segment"] is not None and settings["segment"] > w.raw.size:
                raise ValueError(f"PSD 구간 N={settings['segment']} > {axis} 샘플 수 {w.raw.size}")
    sums: dict[str, tuple[np.ndarray, np.ndarray]] = {}
    counts: dict[str, int] = {}
    segments: dict[str, int] = {}
    for packet in chosen:
        for axis in axes:
            w = _wave(packet, axis)
            if w is None:
                continue
            remaining = target - segments.get(axis, 0)
            if remaining <= 0:
                continue
            try:
                freq, density, used, fs, size = axis_psd(sensor, w, options, settings, unit, max_segments=remaining)
            except (ValueError, TypeError, OverflowError, ZeroDivisionError):
                continue
            if axis not in refs:
                refs[axis] = (fs, size)
            if refs[axis] != (fs, size):
                continue
            if axis not in sums:
                sums[axis] = (freq.copy(), np.zeros_like(density))
                counts[axis] = 0
                segments[axis] = 0
            if not np.array_equal(freq, sums[axis][0]):
                continue
            # 목표 구간 수(target)에 도달할 때까지 패킷별 Welch PSD를 세그먼트 수(used)로 가중 누적한다.
            sums[axis][1][:] += density * used
            counts[axis] += 1
            segments[axis] += used

    enabled = (options["adxl"].get("axes") or {}) if sensor == "ADXL" else {}
    fft: dict[str, tuple[np.ndarray, np.ndarray]] = {}
    axis_rms: dict[str, float] = {}
    details = []
    for axis, (freq, total) in sums.items():
        density = total / segments[axis]
        if sensor == "PIEZO" or _flag(enabled.get(axis), True):
            fft[axis] = (freq / 1000.0, density)
        level = _rms(freq, density)
        if level is not None:
            axis_rms[axis] = level
        details.append(f"{axis}: {counts[axis]}/{len(chosen)} 패킷, {segments[axis]} 구간")

    summary: dict[str, Any] = {"srss": "XYZ 합성 SRSS: 계산 불가 (X/Y/Z 유효 PSD 필요)", "limit": "한계값: -",
                               "judgement": "판정: 데이터 부족", "state": "none", "level": None, "limit_value": None}
    gn: dict[str, Any] = {"ok": False, "f": [], "y": []}
    if sensor == "ADXL" and all(a in sums and segments[a] > 0 for a in ("X", "Y", "Z")):
        xf = sums["X"][0]
        if len(xf) > 1 and all(np.array_equal(sums[a][0], xf) for a in ("Y", "Z")):
            combined = sum(sums[a][1] / segments[a] for a in ("X", "Y", "Z"))
            if _flag(enabled.get("gN"), True):
                gn = {"ok": True, "_f": xf / 1000.0, "_y": combined, "text": "XYZ 합성 PSD"}
            level = _rms(xf, combined)
            summary["level"] = level
            summary["srss"] = f"XYZ 합성 SRSS: {level:.6g} {unit} RMS"
            if unit == "mm/s":
                limit_value = float(limit_for(device))
                over = level > limit_value
                summary.update(limit=f"속도 한계값: {limit_value:.6g} mm/s RMS", judgement="판정: 초과" if over else "판정: 정상",
                               state="over" if over else "ok", limit_value=limit_value)
            else:
                summary.update(limit="속도 한계값: mm/s RMS 선택 시 비교", judgement="판정: 단위 불일치로 비교 안 함")
        else:
            summary["judgement"] = "판정: PSD 주파수축 불일치"
    elif sensor != "ADXL":
        summary.update(srss="XYZ 합성 SRSS: MEMS X/Y/Z에만 적용", judgement="판정: MEMS 장치에서만 지원")

    rms_text = ", ".join(f"{a}={v:.6g} {unit} RMS" for a, v in axis_rms.items()) or "유효 데이터 없음"
    short = any(segments[a] < target for a in segments)
    status = ((" | ".join(details) or "유효 PSD 패킷 없음")
              + f" | 선택 {len(chosen)}/{amount} 패킷 | Overlap={settings['overlap']:g}% | 목표={settings['target_text']}구간"
              + f" | RMS: {rms_text}" + (" | 목표 미달(구간 부족)" if short else "") + (f" | {fill_note}" if fill_note else ""))
    if unit == "mm/s":
        formula = "PSD (속도): Pa[g²/Hz] → Pv[(mm/s)²/Hz] = Pa × (9806.65/(2πf))², f>0 → vRMS[mm/s] = √(Σ Pv×Δf)"
    elif unit == "g":
        formula = "PSD (가속도): Pa[g²/Hz] = Welch 구간 PSD 평균 → aRMS[g] = √(Σ Pa×Δf) | 속도 변환은 mm/s RMS 선택 시 적용"
    else:
        formula = f"PSD ({unit}): P[{unit}²/Hz] = Welch 구간 PSD 평균 → RMS[{unit}] = √(Σ P×Δf) | 속도 변환은 mm/s RMS 선택 시 적용"
    steps = _psd_steps(sensor, options, settings, refs, segments, unit, rms_text, window, beta)
    title = f"PSD | Window={window} | 구간 N={settings['segment_text']}"
    if sums:
        first_f = next(iter(sums.values()))[0]
        if len(first_f) > 1:
            title += f" | Δf={first_f[1] - first_f[0]:.6g} Hz"
    psd = dict(summary, on=True, axis_rms=axis_rms, unit=unit, steps=steps, title=title, empty=not fft,
               segments=dict(segments), target=target)
    psd["warnings"] = _psd_warnings(psd)
    return {"_fft": fft, "fft_label": f"({unit})²/Hz", "fft_x_label": "Frequency (kHz)", "gn": gn,
            "srss": {"ok": False, "f": [], "y": [], "text": title},
            "srss_limit": {"ok": False, "f": [], "y": [], "value": summary.get("limit_value"), "text": "", "device": device},
            "avg_status": status, "psd_formula": formula, "psd": psd}


def _psd_steps(sensor: str, options: dict[str, Any], settings: dict[str, Any], refs: dict[str, tuple[float, int]],
               segments: dict[str, int], unit: str, rms_text: str, window: str, beta: float) -> str:
    """Welch PSD 6단계 연산 과정(원본 -> 전처리 -> 세그먼트 분할 -> 누적 평균 -> 단위 변환 -> RMS 적분) 설명문을 생성한다."""
    if not refs:
        return "PSD 계산 가능한 유효 패킷 없음"
    fs0, n0 = next(iter(refs.values()))
    seg0 = n0 if settings["segment"] is None else settings["segment"]
    overlap = settings["overlap"]
    hop = max(1, seg0 - int(seg0 * overlap / 100))
    k0 = len(range(0, n0 - seg0 + 1, hop)) if seg0 <= n0 else 0
    win = sp.fft_window(seg0, window, beta)
    gain = float(np.dot(win, win))
    block = options["piezo"] if sensor == "PIEZO" else options["adxl"]
    kw = filter_kwargs(block.get("filters"), "FFT")
    hpf = f"HPF={kw['hp_cutoff']:g}Hz/{kw['hp_order']}차 Butterworth" if kw["hpf"] else "HPF=OFF"
    if not kw["lpf"]:
        lpf = "LPF=OFF"
    elif kw["lp_cutoff"] is None:
        lpf = "LPF=Fs/2 상한(실제 필터 우회)"
    else:
        lpf = f"LPF={kw['lp_cutoff']:g}Hz/{kw['lp_order']}차"
    notch = f"Notch={kw['notch_center']:g}Hz±{kw['notch_width']:g}" if kw["notch"] else "Notch=OFF"
    df = fs0 / seg0
    if unit == "mm/s":
        step5 = "⑤ 속도 PSD: Pv(f) = Pa(f) × (9806.65/(2πf))²   [단위: (mm/s)²/Hz, f>0]"
        step6 = f"⑥ 속도 RMS: vRMS = √(Σ Pv(f) × Δf), Δf={df:.6g}Hz → {rms_text}"
    elif unit == "g":
        step5 = "⑤ 가속도 PSD: Pa(f) = 평균된 PSD   [단위: g²/Hz] (속도 PSD 변환 미적용)"
        step6 = f"⑥ 가속도 RMS: aRMS = √(Σ Pa(f) × Δf), Δf={df:.6g}Hz → {rms_text}"
    else:
        step5 = f"⑤ {unit} PSD: P(f) = 평균된 PSD   [단위: {unit}²/Hz] (속도 PSD 변환 미적용)"
        step6 = f"⑥ {unit} RMS: RMS = √(Σ P(f) × Δf), Δf={df:.6g}Hz → {rms_text}"
    return "\n".join((
        f"① 원본: Fs={fs0:g}Hz, N={n0}, T=N/Fs={n0 / fs0:.6g}s, 원본 Δf={fs0 / n0:.6g}Hz",
        f"② 전처리: {hpf}, {lpf}, {notch}, Window={window}, Σw²={gain:.6g}",
        f"③ Welch: 구간 N={seg0}, Δf=Fs/N={df:.6g}Hz, Overlap={overlap:g}%, 이동={hop}샘플, 패킷당 최대 {k0}구간",
        f"④ 평균: Pavg(f)=Σ PSD_i(f)/M, 목표 M={settings['target_text']}, 실제 "
        + (", ".join(f"{a}={segments[a]}구간" for a in segments) or "0구간"),
        step5,
        step6,
    ))


def _psd_warnings(psd: dict[str, Any]) -> list[str]:
    """PSD 결과에 대한 단위 불일치·목표 구간 미달·수평선 미표시 안내 경고 목록을 생성한다."""
    lines = []
    if psd.get("unit") != "mm/s":
        lines.append("⚠ 단위 불일치: 사용자 한계값은 mm/s RMS 기준입니다. 현재 표시 단위와 비교할 수 없어 정상/초과 판정을 하지 않습니다.")
    target = int(psd.get("target") or 0)
    segments = psd.get("segments") or {}
    if not segments:
        lines.append("PSD 평균 상태: 아직 계산 가능한 패킷이 없습니다.")
    else:
        short = [(a, int(k)) for a, k in sorted(segments.items()) if int(k) < target]
        if short:
            lines.append("⚠ PSD 평균 목표 미달: " + ", ".join(f"{a} {k}/{target}구간 (부족 {target - k})" for a, k in short)
                         + " · 확보된 구간만 평균했습니다. 'FFT 평균'을 켜고 개수를 늘리면 여러 패킷을 누적합니다.")
        else:
            lines.append("✓ PSD 평균 목표 충족: " + ", ".join(f"{a} {int(k)}/{target}구간" for a, k in sorted(segments.items())))
    if psd.get("unit") == "mm/s":
        lines.append("ℹ PSD 그래프 Y축은 (mm/s)²/Hz이므로 SRSS·한계값 수평선은 표시하지 않습니다. RMS 판정은 PSD 결과 칸에서 확인합니다.")
    return lines


# ---------------------------------------------------------------- 진입점: 곡선
def _pack_trace(item: dict[str, Any]) -> dict[str, Any]:
    """내부 임시 키(`_f`, `_y`)가 있는 보조 트레이스(`gn`/`srss`/`srss_limit`)를 엔벨로프 패킹한다."""
    out = {k: v for k, v in item.items() if not k.startswith("_")}
    if "_f" in item:
        f, y = pack_pair(item["_f"], item["_y"])
        out["f"], out["y"] = f, y
    return out


def curves(sensor: str, packets: list[dict[str, Any]], index: int, options: dict[str, Any], *, device: str = "",
           limit_for: LimitLookup | None = None) -> dict[str, Any]:
    """패킷 목록에서 index 패킷의 RAW/FFT(또는 PSD)·SRSS·gN·한계선·계산식·회전 후보를 만든다."""
    look = limit_for or (lambda _d: limits.ZONE_LIMIT_DEFAULT)
    if not packets:
        raise ValueError("계산할 진동 패킷이 없습니다.")
    index = max(0, min(len(packets) - 1, int(index)))
    packet = packets[index]
    psd_mode = _flag((options.get("psd") or {}).get("on"))
    averaged, status, chip, avg_formula = ({}, "", "", "")
    if not psd_mode:
        averaged, status, chip, avg_formula = _average(sensor, packets, index, options)
    if sensor == "PIEZO":
        out = _piezo_curves(packet, averaged, options)
    else:
        out = _adxl_curves(packet, averaged, options, packets, index, device, look)
    out["avg_status"] = status
    if avg_formula:
        out["formula"] = out["formula"] + "\n" + avg_formula
    if chip:
        out["info"] = f"{out.get('info') or ''} | {chip}"
    if psd_mode:
        try:
            psd = packet_psd(sensor, packets, index, options, device, look)
            out.update({k: psd[k] for k in ("_fft", "fft_label", "fft_x_label", "gn", "srss", "srss_limit", "avg_status", "psd")})
            kept = [p for p in str(out.get("info") or "").split(" | ") if p and " Hz / " not in p and not p.startswith("peak ")]
            kept += [f"{a} PSD RMS={v:.6g} {psd['psd']['unit']}" for a, v in psd["psd"]["axis_rms"].items()]
            out["info"] = " | ".join(kept)
            out["formula"] = "\n".join(filter(None, (out.get("formula", ""), psd["psd_formula"])))
        except (ValueError, TypeError, OverflowError, ZeroDivisionError) as exc:
            out.update({
                "_fft": {}, "gn": {"ok": False, "f": [], "y": []},
                "srss": {"ok": False, "f": [], "y": [], "text": "PSD 오류: " + str(exc)},
                "srss_limit": {"ok": False, "f": [], "y": [], "value": None}, "avg_status": "PSD 오류: " + str(exc),
                "psd": {"on": True, "error": str(exc), "srss": "XYZ 합성 SRSS: 계산 오류", "limit": "한계값: -",
                        "judgement": "판정: PSD 오류", "state": "none", "steps": "", "warnings": [f"PSD 계산 오류: {exc}"]},
            })
    series = {}
    for axis, (t, y) in out.pop("_series").items():
        pt, py = pack_pair(t, y)
        series[axis] = {"t": pt, "y": py}
    fft = {}
    for axis, (f, y) in out.pop("_fft").items():
        pf, py = pack_pair(f, y)
        fft[axis] = {"f": pf, "y": py}
    out.pop("_spectra", None)
    out["series"] = series
    out["fft"] = fft
    for key in ("gn", "srss", "srss_limit"):
        if isinstance(out.get(key), dict):
            out[key] = _pack_trace(out[key])
    out["fft_log_x"] = _flag(options.get("fft_log_x"))
    out["fft_log_y"] = _flag(options.get("fft_log_y"))
    out["fft_avg"] = {"on": _flag(options.get("fft_avg")) and not psd_mode, "count": str(options.get("fft_avg_count") or "16")}
    return out


# ---------------------------------------------------------------- 속도 RMS 시간 이력
def velocity_history(sensor: str, packets: list[dict[str, Any]], options: dict[str, Any], *, device: str = "",
                     limit_for: LimitLookup | None = None) -> dict[str, Any]:
    """세트(MEMS) 또는 패킷(PIEZO)마다 독립 Welch PSD로 속도 RMS(mm/s)를 구한 시간 이력. 세트끼리 평균하지 않는다."""
    look = limit_for or (lambda _d: limits.ZONE_LIMIT_DEFAULT)
    settings = psd_settings(options)
    if not packets:
        raise ValueError("시간 이력을 계산할 데이터가 없습니다.")
    limit_value = float(look(device)) if sensor == "ADXL" else None
    rows, skipped = [], []
    for number, packet in enumerate(packets, start=1):
        stamp = packet_time(packet)
        label = "세트" if sensor == "ADXL" else "패킷"
        if not stamp:
            skipped.append(f"{number}번째 {label}: 수신 시각 없음")
            continue
        try:
            when = datetime.fromisoformat(stamp.replace("Z", "+00:00"))
            if sensor == "ADXL":
                if any(_wave(packet, a) is None for a in ("X", "Y", "Z")):
                    raise ValueError("X/Y/Z 불완전")
                values, used = {}, {}
                for axis in ("X", "Y", "Z"):
                    f, d, k, _fs, _n = axis_psd("ADXL", _wave(packet, axis), options, settings, "mm/s", max_segments=settings["target"])
                    level = _rms(f, d)
                    if k < 1 or level is None:
                        raise ValueError("PSD 구간 부족")
                    values[axis], used[axis] = level, k
                # X/Y/Z 3축 속도 RMS를 독립 산출한 뒤 3축 합성 SRSS = √(X²+Y²+Z²)와 한계 초과 여부를 기록한다.
                srss = float(np.sqrt(sum(v * v for v in values.values())))
                rows.append({"set": number, "packet_no": packet_no(packet, number), "received_at": stamp,
                             "t": when.timestamp() * 1000.0, "x": values["X"], "y": values["Y"], "z": values["Z"],
                             "srss": srss, "over": srss > (limit_value or math.inf), "segments": used,
                             "packetIds": (packet.get("_meta") or {}).get("ids") or []})
            else:
                w = _wave(packet, "PIEZO")
                if w is None:
                    raise ValueError("PIEZO 없음")
                f, d, k, _fs, _n = axis_psd("PIEZO", w, options, settings, "mm/s", max_segments=settings["target"])
                level = _rms(f, d)
                if k < 1 or level is None:
                    raise ValueError("PSD 구간 부족")
                rows.append({"set": number, "packet_no": packet_no(packet, number), "received_at": stamp,
                             "t": when.timestamp() * 1000.0, "vrms": level, "over": False, "segments": {"PIEZO": k},
                             "packetIds": (packet.get("_meta") or {}).get("ids") or []})
        except (ValueError, TypeError, KeyError, OverflowError, ZeroDivisionError) as exc:
            skipped.append(f"{number}번째 {label}: {exc}")
    rows.sort(key=lambda r: r["t"])
    if not rows:
        raise ValueError("유효한 RMS를 계산하지 못했습니다. " + " / ".join(skipped[:3]))
    return {"sensor": sensor, "rows": rows, "skipped": skipped, "limit": limit_value,
            "device": device, "count": len(packets),
            "settings": {"segment": settings["segment_text"], "overlap": settings["overlap"], "target": settings["target"]}}


# ---------------------------------------------------------------- 분석 데이터 ZIP
EXPORT_FILES = {
    "acceleration": "acceleration_time_history.csv",
    "acc_psd": "averaged_acceleration_psd.csv",
    "velocity_psd": "averaged_velocity_psd.csv",
    "rms": "velocity_rms_history.csv",
}
EXPORT_HEADERS = {
    "acceleration": ["packet_no", "received_at", "axis", "sample_index", "elapsed_s", "raw_acceleration_g", "fft_filtered_acceleration_g"],
    "acc_psd": ["packet_no", "received_at", "axis", "frequency_hz", "psd_g2_per_hz", "welch_segments_used"],
    "velocity_psd": ["packet_no", "received_at", "axis", "frequency_hz", "psd_mm2_per_s2_per_hz", "welch_segments_used"],
    "rms": ["packet_no", "x_received_at", "x_rms_mm_per_s", "y_rms_mm_per_s", "z_rms_mm_per_s", "srss_mm_per_s",
            "srss_limit_mm_per_s", "status", "x_segments", "y_segments", "z_segments"],
}


def _g(value: float) -> str:
    """CSV 출력용 부동소수점을 유효숫자 12자리 일반 표기(`%.12g`) 문자열로 포맷한다."""
    return f"{float(value):.12g}"


def export_zip(sensor: str, packets: list[dict[str, Any]], options: dict[str, Any], *, device: str = "",
               limit_for: LimitLookup | None = None) -> tuple[bytes, dict[str, Any]]:
    """고른 세트(또는 PIEZO 패킷)의 분석 데이터를 ZIP 바이트로. 계산은 속도 RMS 시간 이력과 같다."""
    look = limit_for or (lambda _d: limits.ZONE_LIMIT_DEFAULT)
    settings = psd_settings(options)
    if not packets:
        raise ValueError("내보낼 데이터가 없습니다.")
    axes = _axes_of(sensor)
    block = options["piezo"] if sensor == "PIEZO" else options["adxl"]
    if sensor == "PIEZO":
        to_g = 1000.0 * _num(block.get("vmax"), 3.89) / _num(block.get("amax"), 4096) / _num(block.get("sensitivity"), 100)
    else:
        to_g = _num(block.get("g_per_lsb"), mems.MEMS_DEFAULT_G_PER_LSB)
    if not math.isfinite(to_g) or to_g <= 0:
        raise ValueError("환산 설정 오류")
    limit_value = float(look(device)) if sensor == "ADXL" else None
    window, beta = _psd_window(sensor, options)
    results, skipped = [], []
    for number, packet in enumerate(packets, start=1):
        stamp = packet_time(packet)
        if not stamp:
            skipped.append(f"{number}: 수신 시각 없음")
            continue
        try:
            per: dict[str, Any] = {}
            for axis in axes:
                w = _wave(packet, axis)
                if w is None:
                    raise ValueError(f"{axis} 없음")
                filtered = sp.spectral_filter(w.raw - np.mean(w.raw), w.fs, **filter_kwargs(block.get("filters"), "FFT"))
                f, acc, used, _fs, _n = axis_psd(sensor, w, options, settings, "g", max_segments=settings["target"])
                if used < 1 or len(f) < 2:
                    raise ValueError("PSD 구간 부족")
                vel = np.zeros_like(acc)
                pos = f > 0
                vel[pos] = acc[pos] * (G0 / (2 * np.pi * f[pos])) ** 2
                rms = float(np.sqrt(max(0.0, float(np.sum(vel)) * float(f[1] - f[0]))))
                per[axis] = (w.received_at or stamp, w.raw * to_g, filtered * to_g, w.fs, f, acc, vel, int(used), rms)
        except (ValueError, TypeError, KeyError, OverflowError, ZeroDivisionError) as exc:
            skipped.append(f"{number}: {exc}")
            continue
        results.append((packet_no(packet, number), stamp, per))
    if not results:
        raise ValueError("내보낼 유효한 데이터가 없습니다. " + " / ".join(skipped[:3]))

    # 메모리 버퍼에 UTF-8 BOM(Excel 호환) CSV 4종과 analysis_settings.json을 ZIP(DEFLATE)으로 패키징한다.
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=6) as archive:
        def entry(key: str, header: list[str], rows: Any) -> None:
            """지정 CSV 항목을 UTF-8-SIG 스트림으로 ZIP 아카이브 내부에 기록한다."""
            with archive.open(EXPORT_FILES[key], "w") as raw_stream:
                text = io.TextIOWrapper(raw_stream, encoding="utf-8-sig", newline="")
                writer = csv.writer(text)
                writer.writerow(header)
                writer.writerows(rows)
                text.flush()
                text.detach()

        entry("acceleration", EXPORT_HEADERS["acceleration"], (
            (no, per[a][0], a, j, f"{j / per[a][3]:.9g}", _g(r), _g(d))
            for no, _t, per in results for a in axes for j, (r, d) in enumerate(zip(per[a][1], per[a][2]))
        ))
        entry("acc_psd", EXPORT_HEADERS["acc_psd"], (
            (no, per[a][0], a, _g(f), _g(p), per[a][7]) for no, _t, per in results for a in axes for f, p in zip(per[a][4], per[a][5])
        ))
        entry("velocity_psd", EXPORT_HEADERS["velocity_psd"], (
            (no, per[a][0], a, _g(f), _g(v), per[a][7]) for no, _t, per in results for a in axes for f, v in zip(per[a][4], per[a][6])
        ))
        if sensor == "ADXL":
            def rms_rows() -> Any:
                for no, stamp, per in results:
                    vals = [per[a][8] for a in ("X", "Y", "Z")]
                    srss = math.sqrt(sum(v * v for v in vals))
                    yield (no, stamp, *(_g(v) for v in vals), _g(srss), _g(limit_value or 0),
                           "초과" if limit_value is not None and srss > limit_value else "정상", *(per[a][7] for a in ("X", "Y", "Z")))
            entry("rms", EXPORT_HEADERS["rms"], rms_rows())
        else:
            entry("rms", ["packet_no", "received_at", "vrms_mm_per_s", "segments"],
                  ((no, stamp, _g(per["PIEZO"][8]), per["PIEZO"][7]) for no, stamp, per in results))
        info = {
            "data_description": f"{'ADXL 세트' if sensor == 'ADXL' else 'PIEZO 패킷'}별 Welch PSD / 속도 RMS (sensor-platform 내보내기, web_db v073 형식)",
            "device": device,
            "count_exported": len(results),
            "count_requested": len(packets),
            "skipped": skipped,
            "psd_segment_n": settings["segment_text"],
            "psd_overlap_percent": settings["overlap"],
            "psd_average_target_segments": settings["target"],
            "psd_window": window,
            "window_beta": beta,
            "fft_filters": filter_kwargs(block.get("filters"), "FFT"),
            "mems_frequency_sensitivity_correction": _correction(options) if sensor == "ADXL" else None,
            "g_per_unit": to_g,
            "srss_limit_mm_per_s": limit_value,
            "time_reference": "received_at (수신 시각, 센서 측정 시각 아님)",
            "psd_description": "세트/패킷마다 Welch PSD를 별도 계산 (서로 평균하지 않음).",
            "velocity_conversion": "Pv[(mm/s)^2/Hz] = Pa[g^2/Hz] * (9806.65 / (2*pi*f))^2, f>0",
            "rms_calculation": "vRMS[mm/s] = sqrt(sum(Pv * delta_f)); SRSS=sqrt(X^2+Y^2+Z^2)",
        }
        archive.writestr("analysis_settings.json", json.dumps(info, ensure_ascii=False, indent=2, default=str))
    meta = {"good": len(results), "requested": len(packets), "skipped": skipped,
            "files": list(EXPORT_FILES.values()) + ["analysis_settings.json"]}
    return buf.getvalue(), meta
