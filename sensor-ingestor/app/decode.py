"""수신 패킷 분류(진동 PIEZO·ADXL / 초음파 ULTRASONIC), 프로토콜 점검, HEX 디코드.

기존 web_db/src/decode.py, web_db/src/signal.py(프로필 상수), web_ultrasonic/src/decode.py의
검증된 센서 프로토콜 규칙을 통합 플랫폼용으로 이식했다.
"""

from __future__ import annotations

import re
from typing import Any

import numpy as np

# ---------------- 진동 샘플링 프로필 상수 ----------------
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

ADXL_CODE_TO_RATE = {
    int(code, 16): float(rate)
    for rate, code in ADXL_RATE_TO_CODE.items()
}

PIEZO_SAMPLE_RATES = ("512", "1280", "2560", "5120", "12800", "25600")
ADXL_SAMPLE_RATES = ("100", "200", "400", "800", "1600", "3200")
SAMPLE_COUNTS = ("1024", "2048", "4096", "8192")

PIEZO_SAMPLE_PROFILES = tuple(
    (rate, count, f"{rate} Hz + {count}")
    for rate in PIEZO_SAMPLE_RATES
    for count in SAMPLE_COUNTS
)
ADXL_SAMPLE_PROFILES = tuple(
    (rate, count, f"{rate} Hz + {count}")
    for rate in ADXL_SAMPLE_RATES
    for count in SAMPLE_COUNTS
)

PIEZO_PROFILE_LABELS = tuple(item[2] for item in PIEZO_SAMPLE_PROFILES)
ADXL_PROFILE_LABELS = tuple(item[2] for item in ADXL_SAMPLE_PROFILES)

PIEZO_PROFILE_MAP = {label: (rate, count) for rate, count, label in PIEZO_SAMPLE_PROFILES}
ADXL_PROFILE_MAP = {label: (rate, count) for rate, count, label in ADXL_SAMPLE_PROFILES}

# 신규 진동 프로토콜 acqStatus 규격 1.10
PROTOCOL_ACQ_STATUSES = frozenset({
    "OK",
    "CMD_TIMEOUT_FALLBACK",
    "ACQ_TIMEOUT",
    "SENSOR_ERROR",
    "INVALID_CONFIG",
    "ABORTED",
    "FRAME_ACK_TIMEOUT",
})

_HEX_ADXL_2CHAR = re.compile(r"0[89A-Fa-f]")


def normalize_mac(value: Any) -> str:
    """DB ascii_bin + CHECK (mac = UPPER(mac)) 규칙에 맞춰 TRIM + UPPER 정규화한다."""
    return str(value or "").strip().upper()


def safe_filename(value: Any) -> str:
    """파일 이름에 쓸 수 없는 문자를 밑줄로 바꾼다."""
    text = str(value or "UNKNOWN").strip()
    text = re.sub(r"[^0-9A-Za-z._-]+", "_", text)
    return text or "UNKNOWN"


def parse_sample_rate_int(value: Any) -> int | None:
    """MariaDB packet.sample_rate (INT NULL) 저장용 정수 변환.

    - '0x0F' / '0F' 같은 ADXL 코드 문자열 -> 15 (INT)
    - '3200' / 25600 / 3200.0 -> 3200 / 25600 (INT)
    - 빈 값 또는 해석 불가 -> None
    """
    if value in (None, "") or isinstance(value, bool):
        return None
    if isinstance(value, int):
        return value
    s = str(value).strip()
    if not s:
        return None
    if s.lower().startswith("0x"):
        try:
            return int(s, 16)
        except ValueError:
            return None
    if _HEX_ADXL_2CHAR.fullmatch(s):
        try:
            return int(s, 16)
        except ValueError:
            return None
    try:
        num = float(s)
        if not np.isfinite(num):
            return None
        return int(round(num))
    except ValueError:
        return None


def parse_int_or_none(value: Any) -> int | None:
    """정수 변환. 비었거나 유효하지 않으면 None."""
    if value in (None, "") or isinstance(value, bool):
        return None
    try:
        num = float(str(value).strip())
        if not np.isfinite(num):
            return None
        return int(num)
    except ValueError:
        return None


def parse_float_or_none(value: Any) -> float | None:
    """실수 변환. 유한하지 않거나 비었으면 None."""
    if value in (None, "") or isinstance(value, bool):
        return None
    try:
        num = float(value)
        return num if np.isfinite(num) else None
    except (TypeError, ValueError):
        return None


def parse_seq(seq_value: Any) -> tuple[int, int]:
    """seq의 상위 4bit(센서/축)와 하위 4bit(프레임)를 추출한다."""
    if isinstance(seq_value, bool):
        raise ValueError("seq bool 값은 허용하지 않습니다.")
    if isinstance(seq_value, int):
        seq_int = seq_value
    else:
        s = str(seq_value or "").strip()
        if not s:
            raise ValueError("seq 값이 비어 있습니다.")
        if s.lower().startswith("0x"):
            s = s[2:]
        seq_int = int(s, 16)
    if seq_int < 0:
        raise ValueError("seq는 음수일 수 없습니다.")
    return (seq_int >> 4) & 0x0F, seq_int & 0x0F


def is_vibration_packet(obj: Any) -> bool:
    """진동(PIEZO·ADXL) 패킷 여부: samplerate와 numofsample이 둘 다 비어 있지 않아야 함."""
    if not isinstance(obj, dict):
        return False
    return str(obj.get("samplerate") if obj.get("samplerate") is not None else "").strip() != "" and (
        str(obj.get("numofsample") if obj.get("numofsample") is not None else "").strip() != ""
    )


def classify_vibration(obj: Any) -> tuple[str, int] | None:
    """진동 패킷을 PIEZO 또는 ADXL-X/Y/Z로 분류한다."""
    if not is_vibration_packet(obj):
        return None
    try:
        sensor_type, frame = parse_seq(obj.get("seq"))
    except Exception:
        return None
    names = {0: "PIEZO", 1: "ADXL-X", 2: "ADXL-Y", 3: "ADXL-Z"}
    name = names.get(sensor_type)
    if name is None:
        return None
    return name, frame


def classify_ultrasonic(obj: Any, topic: str = "") -> bool:
    """초음파(H) 판별. 진동 패킷(samplerate·numofsample 모두 존재)은 D/ 토픽이어도 초음파로 보지 않는다."""
    if not isinstance(obj, dict):
        return False
    sensor_data = obj.get("sensorData")
    if not isinstance(sensor_data, str) or not sensor_data.strip():
        return False
    if is_vibration_packet(obj):
        return False
    topic_str = str(topic or "")
    topic_lower = topic_str.lower()
    if "ultrasonic" in topic_lower or "/ultra" in topic_lower:
        return True
    if topic_str.startswith("D/"):
        return True
    has_rate = obj.get("samplerate") not in (None, "")
    has_count = obj.get("numofsample") not in (None, "")
    return not has_rate and not has_count


def unescape_bytes(data: bytes) -> bytes:
    """통신 escape 복원: 7D 5E -> 7E, 7D 5D -> 7D."""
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
    """수신 JSON/DB의 samplerate(또는 ADXL 코드값)를 실제 Hz로 정규화한다."""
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


def _decode_sensor_words(
    sensor_hex: str,
    numofsample: Any = None,
    label: str = "SENSOR",
    restore_escape: bool = True,
) -> np.ndarray:
    if not isinstance(sensor_hex, str):
        raise ValueError(f"{label} sensorData가 문자열이 아닙니다.")
    sensor_hex = "".join(sensor_hex.split())
    if len(sensor_hex) % 2:
        raise ValueError(f"{label} sensorData HEX 길이가 홀수입니다.")
    raw = bytes.fromhex(sensor_hex)
    restored = unescape_bytes(raw) if restore_escape else raw
    if len(restored) % 2:
        raise ValueError(
            f"{label} {'escape 복원 후' if restore_escape else '원본'} byte 길이가 홀수입니다: {len(restored)}"
        )
    if numofsample not in (None, "", 0, "0"):
        expected_bytes = int(numofsample) * 2
        if len(restored) != expected_bytes:
            raise ValueError(f"{label} 길이 불일치: restored={len(restored)} expected={expected_bytes}")
    return np.frombuffer(restored, dtype=">i2").astype(np.float64)


def decode_vibration_samples(sensor_hex: str, numofsample: Any = None) -> np.ndarray:
    """ADXL(MEMS) 샘플 디코딩 (escape 복원 없이 signed int16 big-endian)."""
    return _decode_sensor_words(sensor_hex, numofsample, label="ADXL", restore_escape=False)


def decode_piezo_samples(sensor_hex: str, numofsample: Any = None, new_protocol: bool = False) -> np.ndarray:
    """PIEZO 샘플 디코딩 (신규 acqStatus 프로토콜은 escape 미복원, 구형은 복원)."""
    return _decode_sensor_words(sensor_hex, numofsample, label="PIEZO", restore_escape=not new_protocol)


def inspect_vibration_protocol(obj: Any) -> tuple[bool, list[str]]:
    """신규 진동 프로토콜(acqStatus 포함) 점검. (신규 여부, 경고 목록) 반환."""
    if not isinstance(obj, dict):
        return False, ["JSON 객체가 아닙니다"]
    if "acqStatus" not in obj:
        return False, []
    warnings: list[str] = []
    status = str(obj.get("acqStatus") or "").strip().upper()
    if status != "OK":
        detail = "알 수 없는 상태" if status not in PROTOCOL_ACQ_STATUSES else "센싱 상태 오류"
        warnings.append(f"acqStatus={status or '(빈 값)'} ({detail})")
    try:
        count = int(obj.get("numofsample"))
        sensor_data = obj.get("sensorData")
        if count < 0:
            warnings.append("numofsample 음수")
        elif not isinstance(sensor_data, str):
            warnings.append("sensorData가 HEX 문자열이 아닙니다")
        elif len(sensor_data) != count * 4:
            warnings.append(f"sensorData HEX 길이 불일치: {len(sensor_data)} != {count}*4")
        elif any(c not in "0123456789abcdefABCDEF" for c in sensor_data):
            warnings.append("sensorData에 HEX가 아닌 문자가 있습니다")
    except (TypeError, ValueError):
        warnings.append("numofsample이 정수가 아닙니다")
    return True, warnings


def decode_ultrasonic_samples(sensor_hex: str) -> tuple[np.ndarray, np.ndarray, dict[str, Any]]:
    """초음파 H 프레임 디코딩: 12B 헤더 + 320 * float32 LE = 1292 bytes."""
    if not isinstance(sensor_hex, str):
        raise ValueError("ULTRASONIC sensorData가 문자열이 아닙니다.")
    sensor_hex = "".join(sensor_hex.split())
    if len(sensor_hex) % 2:
        raise ValueError("ULTRASONIC sensorData HEX 길이가 홀수입니다.")

    raw_input = bytes.fromhex(sensor_hex)
    expected_bytes = 12 + (320 * 4)  # 1292

    if len(raw_input) == expected_bytes:
        raw = raw_input
        escape_mode = "already_unescaped_by_length"
    else:
        raw = unescape_bytes(raw_input)
        escape_mode = "fallback_unescape"

    if len(raw) != expected_bytes:
        raise ValueError(
            f"ULTRASONIC payload 길이 불일치: input={len(raw_input)} bytes, "
            f"restored={len(raw)} bytes, expected={expected_bytes} bytes"
        )

    restored_hex = raw.hex().upper()
    min_khz = int(restored_hex[16:18], 16)
    interval_hz = int(restored_hex[18:20], 16)
    if interval_hz <= 0:
        raise ValueError(f"ULTRASONIC intervalHz가 0 이하입니다: {interval_hz}")

    payload = raw[12:]
    samples = np.frombuffer(payload, dtype="<f4", count=320).astype(np.float64, copy=True)
    if len(samples) != 320:
        raise ValueError(f"ULTRASONIC float 개수 불일치: {len(samples)} / expected 320")
    if not np.all(np.isfinite(samples)):
        raise ValueError("ULTRASONIC 샘플에 유효하지 않은 값(NaN/Inf)이 있습니다.")

    freq_khz = float(min_khz) + np.arange(len(samples), dtype=np.float64) * (float(interval_hz) / 1000.0)
    meta = {
        "input_bytes": len(raw_input),
        "restored_bytes": len(raw),
        "escape_mode": escape_mode,
        "minKhz": int(min_khz),
        "intervalHz": int(interval_hz),
        "sample_count": len(samples),
        "freq_start_khz": float(freq_khz[0]) if len(freq_khz) else float(min_khz),
        "freq_end_khz": float(freq_khz[-1]) if len(freq_khz) else float(min_khz),
    }
    return samples, freq_khz, meta
