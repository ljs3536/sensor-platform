"""수신 패킷 분류(진동 PIEZO·ADXL / 초음파 ULTRASONIC), 프로토콜 점검, HEX 바이너리 디코드 모듈.

역할 및 책임:
- 진동(PIEZO/ADXL) 샘플링 프로필·ADXL 레지스터 코드 상수와 신규 프로토콜 `acqStatus` 규격을 정의한다.
- MQTT/CSV에서 유입된 JSON 패킷이 진동인지 초음파인지 판별하고, 신규 진동 프로토콜 무결성 점검과
  통신 escape(`0x7D 0x5E`/`0x7D 0x5D`) 복원 및 NumPy 샘플 디코딩을 수행한다.
- MAC 대문자 정규화, 안전한 파일명 정제, DB `sample_rate` 정수/실수 파싱 유틸리티를 제공한다.

주요 연동 대상:
- NumPy, `app.ingestor_service`, `app.db_writer`, `app.csv_importer`, `app.csv_writer`,
  `app.commands`, `app.dedup`, `app.main`.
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
    """MariaDB `ascii_bin` + `CHECK (mac = UPPER(mac))` 제약에 맞춰 공백 제거 및 대문자화한다.

    Args:
        value: 원본 MAC 문자열(또는 None).

    Returns:
        앞뒤 공백이 제거되고 대문자로 정규화된 MAC 문자열.
    """
    return str(value or "").strip().upper()


def safe_filename(value: Any) -> str:
    """운영체제 파일 이름에 쓸 수 없는 특수 문자를 밑줄(`_`)로 치환한다.

    Args:
        value: 파일명 구성에 사용할 원본 식별자(MAC, 센서 타입 등).

    Returns:
        영숫자·`.`·`_`·`-`만 남긴 안전한 파일명 문자열(비어 있으면 `'UNKNOWN'`).
    """
    text = str(value or "UNKNOWN").strip()
    text = re.sub(r"[^0-9A-Za-z._-]+", "_", text)
    return text or "UNKNOWN"


def parse_sample_rate_int(value: Any) -> int | None:
    """MariaDB `packet.sample_rate` (`INT NULL`) 컬럼 저장용 정수로 변환한다.

    ADXL 16진 코드(`'0x0F'`, `'0F'`)는 10진 코드 정수(`15`)로 저장하며,
    PIEZO/Hz 숫자(`'25600'`, `3200.0`)는 반올림 정수로 변환한다.

    Args:
        value: 패킷의 `samplerate` 원본 값.

    Returns:
        변환된 정수 또는 해석 불가/빈 값일 때 None.
    """
    if value in (None, "") or isinstance(value, bool):
        return None
    if isinstance(value, int):
        return value
    s = str(value).strip()
    if not s:
        return None
    # '0x0F' 형식의 16진수 코드 처리
    if s.lower().startswith("0x"):
        try:
            return int(s, 16)
        except ValueError:
            return None
    # '08'~'0F' 2자리 HEX ADXL 코드 처리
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
    """임의 입력을 정수로 변환한다. bool·빈 값·NaN/Inf·파싱 실패 시 None을 반환한다."""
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
    """임의 입력을 유한한 실수로 변환한다. bool·빈 값·NaN/Inf·파싱 실패 시 None을 반환한다."""
    if value in (None, "") or isinstance(value, bool):
        return None
    try:
        num = float(value)
        return num if np.isfinite(num) else None
    except (TypeError, ValueError):
        return None


def parse_seq(seq_value: Any) -> tuple[int, int]:
    """진동 패킷 `seq` 1바이트에서 상위 4비트(센서/축 코드)와 하위 4비트(프레임 번호)를 분리한다.

    상위 4비트 매핑: `0=PIEZO`, `1=ADXL-X`, `2=ADXL-Y`, `3=ADXL-Z`.

    Args:
        seq_value: `seq` 정수 또는 HEX 문자열(예: `'10'`, `'0x21'`).

    Returns:
        `(sensor_type_nibble, frame_nibble)` 튜플(각각 0~15).

    Raises:
        ValueError: bool, 빈 문자열, 음수, 또는 16진 파싱 불가 시.
    """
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
    """패킷이 진동(PIEZO·ADXL) 규격인지 판별한다.

    `samplerate`와 `numofsample` 필드가 모두 비어 있지 않아야 진동 패킷으로 인정한다.
    """
    if not isinstance(obj, dict):
        return False
    return str(obj.get("samplerate") if obj.get("samplerate") is not None else "").strip() != "" and (
        str(obj.get("numofsample") if obj.get("numofsample") is not None else "").strip() != ""
    )


def classify_vibration(obj: Any) -> tuple[str, int] | None:
    """진동 패킷을 `PIEZO` 또는 `ADXL-X`/`ADXL-Y`/`ADXL-Z`와 프레임 번호로 분류한다.

    Args:
        obj: 수신 JSON dict.

    Returns:
        `(sensor_label, frame_no)` 튜플. 진동 패킷이 아니거나 `seq` 해석 실패 시 None.
    """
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
    """수신 패킷이 초음파(H 프레임) 데이터인지 판별한다.

    `D/` 토픽으로 진동 패킷이 들어오는 경우를 오분류하지 않도록 `is_vibration_packet(obj)`가
    참이면 무조건 False를 반환한다.

    Args:
        obj: 수신 JSON dict.
        topic: MQTT 수신 토픽 문자열(예: `'D/<MAC>'`, `'V/<MAC>'`).

    Returns:
        초음파 패킷으로 판정되면 True, 아니면 False.
    """
    if not isinstance(obj, dict):
        return False
    sensor_data = obj.get("sensorData")
    if not isinstance(sensor_data, str) or not sensor_data.strip():
        return False
    # 진동 필수 필드(samplerate + numofsample)가 둘 다 있으면 D/ 토픽이어도 진동으로 처리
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
    """구형 시리얼/게이트웨이 프레이밍 escape 시퀀스를 원본 바이트로 복원한다.

    복원 규칙: `7D 5E -> 7E`, `7D 5D -> 7D`.

    Args:
        data: escape 처리된 원본 바이트열.

    Returns:
        escape가 복원된 바이트열.
    """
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
    """수신 JSON 또는 DB의 `samplerate`(ADXL 레지스터 코드 포함)를 실제 샘플링 주파수(Hz)로 환산한다.

    Args:
        sensor_kind: 센서 종류(`'ADXL'` 또는 `'PIEZO'`).
        value: 원본 `samplerate` 값(`'0x0F'`, `'0F'`, `15`, `'25600'` 등).
        default_rate: 값이 비었거나 변환 실패 시 반환할 기본 Hz.

    Returns:
        실제 샘플링 주파수(Hz) 실수값.
    """
    try:
        if value in (None, ""):
            return float(default_rate)
        s = str(value).strip()
        if not s:
            return float(default_rate)
        if str(sensor_kind).upper() == "ADXL":
            # ADXL은 0x08~0x0F(10진수 8~15) 코드를 실제 Hz(25~3200)로 매핑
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
    """16비트 signed big-endian(`>i2`) 진동 센서 HEX 페이로드를 `float64` 샘플 배열로 디코딩한다.

    Args:
        sensor_hex: HEX 인코딩된 `sensorData` 문자열.
        numofsample: 기대 샘플 개수(지정 시 복원 바이트 길이 == `numofsample * 2` 검증).
        label: 오류 메시지에 표기할 센서 이름(`'ADXL'`, `'PIEZO'`).
        restore_escape: True이면 바이트 변환 후 `unescape_bytes()` 복원 수행.

    Returns:
        디코딩된 `float64` 1차원 NumPy 배열.

    Raises:
        ValueError: 문자열이 아니거나 HEX/바이트 길이가 홀수이거나 기대 샘플 수와 불일치할 때.
    """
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
    # 센서 펌웨어 진동 원시 데이터는 big-endian signed int16(샘플당 2바이트)
    return np.frombuffer(restored, dtype=">i2").astype(np.float64)


def decode_vibration_samples(sensor_hex: str, numofsample: Any = None) -> np.ndarray:
    """ADXL(MEMS) 진동 샘플을 디코딩한다(escape 복원 없이 signed int16 big-endian)."""
    return _decode_sensor_words(sensor_hex, numofsample, label="ADXL", restore_escape=False)


def decode_piezo_samples(sensor_hex: str, numofsample: Any = None, new_protocol: bool = False) -> np.ndarray:
    """PIEZO 진동 샘플을 디코딩한다.

    신규 `acqStatus` 프로토콜(`new_protocol=True`)은 게이트웨이 escape가 제거되었으므로 미복원하고,
    구형 프로토콜(`new_protocol=False`)은 `7D 5E`/`7D 5D` escape 복원을 적용한다.
    """
    return _decode_sensor_words(sensor_hex, numofsample, label="PIEZO", restore_escape=not new_protocol)


def inspect_vibration_protocol(obj: Any) -> tuple[bool, list[str]]:
    """신규 진동 프로토콜(`acqStatus` 필드 포함)의 상태 코드 및 HEX 길이·문자 무결성을 점검한다.

    `acqStatus` 키가 없는 구형 패킷은 `(False, [])`를 반환해 기존 경로를 그대로 탄다.
    경고가 1건 이상 반환되면 호출부에서 그래프·DB 적재를 제외하고 원본 HEX CSV만 남긴다.

    Args:
        obj: 수신 JSON dict(또는 CSV에서 재구성한 점검용 dict).

    Returns:
        `(is_new_protocol, warnings)` 튜플.
    """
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
        # 신규 프로토콜은 escape가 없으므로 1샘플(2B) == HEX 4글자 정확히 일치해야 함
        elif len(sensor_data) != count * 4:
            warnings.append(f"sensorData HEX 길이 불일치: {len(sensor_data)} != {count}*4")
        elif any(c not in "0123456789abcdefABCDEF" for c in sensor_data):
            warnings.append("sensorData에 HEX가 아닌 문자가 있습니다")
    except (TypeError, ValueError):
        warnings.append("numofsample이 정수가 아닙니다")
    return True, warnings


def decode_ultrasonic_samples(sensor_hex: str) -> tuple[np.ndarray, np.ndarray, dict[str, Any]]:
    """초음파 H 프레임(12B 헤더 + 320개 float32 LE = 1,292B)을 디코딩해 FFT 크기·주파수·메타를 반환한다.

    입력 바이트가 정확히 1,292바이트이면 이미 escape 복원된 프레임으로 간주해 바로 파싱하고,
    길이가 다르면 `unescape_bytes()` 폴백 복원을 시도한다.

    Args:
        sensor_hex: 초음파 패킷의 `sensorData` HEX 문자열.

    Returns:
        `(samples, freq_khz, meta)` 3-튜플:
        - `samples`: 320점 FFT 크기 `M` (`float64` 배열)
        - `freq_khz`: 각 bin에 대응하는 주파수(kHz, `float64` 배열)
        - `meta`: `minKhz`, `intervalHz`, `freq_start_khz`, `freq_end_khz`, `escape_mode` 등 메타 dict

    Raises:
        ValueError: HEX 형식 오류, 1,292B 길이 불일치, `intervalHz <= 0`, 또는 NaN/Inf 포함 시.
    """
    if not isinstance(sensor_hex, str):
        raise ValueError("ULTRASONIC sensorData가 문자열이 아닙니다.")
    sensor_hex = "".join(sensor_hex.split())
    if len(sensor_hex) % 2:
        raise ValueError("ULTRASONIC sensorData HEX 길이가 홀수입니다.")

    raw_input = bytes.fromhex(sensor_hex)
    expected_bytes = 12 + (320 * 4)  # 1292: 12B 헤더 + 320개 4B float32

    # 길이가 이미 1292B이면 불필요한 unescape로 정상 데이터 0x7D가 손상되는 것을 방지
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

    # 12B 헤더 중 바이트 오프셋 8(HEX 16:18) = 시작 주파수 minKhz, 오프셋 9(HEX 18:20) = bin 간격 intervalHz
    restored_hex = raw.hex().upper()
    min_khz = int(restored_hex[16:18], 16)
    interval_hz = int(restored_hex[18:20], 16)
    if interval_hz <= 0:
        raise ValueError(f"ULTRASONIC intervalHz가 0 이하입니다: {interval_hz}")

    # 헤더 12바이트 이후 320개 little-endian float32 FFT 크기 M 추출
    payload = raw[12:]
    samples = np.frombuffer(payload, dtype="<f4", count=320).astype(np.float64, copy=True)
    if len(samples) != 320:
        raise ValueError(f"ULTRASONIC float 개수 불일치: {len(samples)} / expected 320")
    if not np.all(np.isfinite(samples)):
        raise ValueError("ULTRASONIC 샘플에 유효하지 않은 값(NaN/Inf)이 있습니다.")

    # 각 주파수 bin 축(kHz) = minKhz + idx * (intervalHz / 1000)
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
