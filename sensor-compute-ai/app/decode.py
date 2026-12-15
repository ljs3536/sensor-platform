"""진동(PIEZO·ADXL) 및 초음파(ULTRASONIC) HEX 디코드 및 ADXL 세트 묶기."""

from __future__ import annotations

import re
from typing import Any

import numpy as np

ADXL_RATE_TO_CODE = {
    "25": "0x08",
    "50": "0x09",
    "100": "0x0A",
    "200": "0x0B",
    "400": "0x0C",
    "800": "0x0D",
    "1600": "0x0E",
    "3200": "0x0F",
}
ADXL_CODE_TO_RATE = {int(code, 16): float(rate) for rate, code in ADXL_RATE_TO_CODE.items()}
_HEX_ADXL_2CHAR = re.compile(r"0[89A-Fa-f]")


def normalize_mac(value: Any) -> str:
    return str(value or "").strip().upper()


def unescape_bytes(data: bytes) -> bytes:
    result = bytearray()
    i = 0
    n = len(data)
    while i < n:
        if data[i] == 0x7D and i + 1 < n:
            nxt = data[i + 1]
            if nxt == 0x5E:
                result.append(0x7E)
                i += 2
                continue
            if nxt == 0x5D:
                result.append(0x7D)
                i += 2
                continue
        result.append(data[i])
        i += 1
    return bytes(result)


def normalize_sample_rate(sensor_kind: str, value: Any, default_rate: float) -> float:
    try:
        if value in (None, ""):
            return float(default_rate)
        s = str(value).strip()
        if not s:
            return float(default_rate)
        if str(sensor_kind).upper() == "ADXL":
            if s.lower().startswith("0x"):
                code = int(s, 16)
                if code in ADXL_CODE_TO_RATE:
                    return ADXL_CODE_TO_RATE[code]
            if _HEX_ADXL_2CHAR.fullmatch(s):
                code = int(s, 16)
                if code in ADXL_CODE_TO_RATE:
                    return ADXL_CODE_TO_RATE[code]
            numeric = float(s)
            code = int(numeric)
            if numeric == code and code in ADXL_CODE_TO_RATE:
                return ADXL_CODE_TO_RATE[code]
            return numeric
        return float(s)
    except Exception:
        return float(default_rate)


def decode_vibration_hex(
    sensor_kind: str,
    sensor_hex: str,
    sample_rate_val: Any = None,
    *,
    num_samples: Any = None,
    new_protocol: bool = True,
) -> tuple[np.ndarray, float]:
    """진동 HEX -> (signed int16 float64 샘플 배열, 실제 Hz)."""
    cleaned = "".join(str(sensor_hex or "").split())
    if not cleaned or len(cleaned) % 2:
        raise ValueError(f"{sensor_kind} sensorData HEX 길이 오류")
    raw = bytes.fromhex(cleaned)
    kind = str(sensor_kind or "ADXL").upper()
    restored = unescape_bytes(raw) if (kind == "PIEZO" and not new_protocol) else raw
    if len(restored) % 2:
        raise ValueError(f"{kind} 바이트 길이가 홀수입니다: {len(restored)}")
    if num_samples not in (None, "", 0, "0"):
        expected = int(num_samples) * 2
        if len(restored) != expected:
            # 구형 패킷이 이미 unescape 되어 DB에 저장된 경우도 안전하게 체크
            if len(raw) == expected:
                restored = raw
            else:
                raise ValueError(f"{kind} 길이 불일치: restored={len(restored)} expected={expected}")
    samples = np.frombuffer(restored, dtype=">i2").astype(np.float64)
    default_fs = 3200.0 if kind == "ADXL" else 25600.0
    fs = normalize_sample_rate(kind, sample_rate_val, default_fs)
    return samples, float(fs)


def decode_ultrasonic_hex(sensor_hex: str) -> tuple[np.ndarray, np.ndarray, dict[str, Any]]:
    """초음파 H 프레임 HEX -> (magnitude[320], freq_khz[320], meta)."""
    cleaned = "".join(str(sensor_hex or "").split())
    if not cleaned or len(cleaned) % 2:
        raise ValueError("ULTRASONIC sensorData HEX 길이 오류")
    raw_input = bytes.fromhex(cleaned)
    expected = 12 + 320 * 4
    raw = raw_input if len(raw_input) == expected else unescape_bytes(raw_input)
    if len(raw) != expected:
        raise ValueError(f"초음파 H 프레임 {len(raw)}바이트 (정상 {expected}바이트)")
    start_khz = int(raw[8])
    step_hz = int(raw[9])
    if step_hz <= 0:
        raise ValueError(f"초음파 주파수 간격 오류: {step_hz} Hz")
    amplitude = np.frombuffer(raw, dtype="<f4", count=320, offset=12).astype(np.float64, copy=True)
    if not np.all(np.isfinite(amplitude)):
        raise ValueError("초음파 주파수 값에 NaN/Inf가 포함되어 있습니다")
    freq_khz = float(start_khz) + np.arange(320, dtype=np.float64) * (float(step_hz) / 1000.0)
    meta = {
        "minKhz": start_khz,
        "intervalHz": step_hz,
        "sample_count": 320,
        "freq_start_khz": float(freq_khz[0]),
        "freq_end_khz": float(freq_khz[-1]),
    }
    return amplitude, freq_khz, meta


def seq_low(seq: Any) -> int | None:
    if isinstance(seq, bool):
        return None
    if isinstance(seq, int):
        return seq & 15 if seq >= 0 else None
    text = str(seq or "").strip()
    if not text:
        return None
    if text.lower().startswith("0x"):
        text = text[2:]
    try:
        return int(text, 16) & 15
    except ValueError:
        return None


def continues_set(last_axis: str | None, last_low: int | None, axis: str | None, low: int | None) -> bool:
    if last_axis not in ("X", "Y", "Z") or axis not in ("X", "Y", "Z"):
        return False
    if last_low is None or low is None:
        return False
    prev = ("X", "Y", "Z").index(last_axis)
    idx = ("X", "Y", "Z").index(axis)
    if idx <= prev:
        return False
    return ((last_low + (idx - prev)) & 15) == low


def group_adxl_complete_sets(rows: list[dict[str, Any]]) -> list[dict[str, dict[str, Any]]]:
    """id 순 ADXL 패킷 목록을 완성된 X/Y/Z 세트 목록으로 묶는다."""
    sets: list[dict[str, dict[str, Any]]] = []
    current: dict[str, dict[str, Any]] = {}
    last_axis: str | None = None
    last_low: int | None = None
    for row in rows:
        axis = str(row.get("axis") or "").strip().upper()
        low = seq_low(row.get("seq"))
        if current and not continues_set(last_axis, last_low, axis, low):
            sets.append(current)
            current = {}
        if axis in ("X", "Y", "Z"):
            current[axis] = row
            last_axis, last_low = axis, low
    if current:
        sets.append(current)
    return [item for item in sets if all(a in item for a in ("X", "Y", "Z"))]
