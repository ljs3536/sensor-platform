"""진동(PIEZO·ADXL) 및 초음파(ULTRASONIC) HEX 페이로드 디코딩 및 ADXL 3축 세트 묶기 모듈.

역할 및 책임:
- 구형 시리얼 프레임의 바이트 이스케이프(`0x7D 0x5E` -> `0x7E`, `0x7D 0x5D` -> `0x7D`) 복원.
- ADXL 레지스터 샘플링 코드(`0x08`~`0x0F` -> 25~3200 Hz) 정규화 및 빅엔디안 `int16` 진동 파형 디코딩.
- 초음파 H 프레임(12바이트 헤더 + 리틀엔디안 `float32` 320빈 스펙트럼 = 1292바이트) 디코딩 및 주파수 축 생성.
- 순차 `seq` 하위 니블(4비트) 규칙을 이용해 ADXL X/Y/Z 패킷을 완전한 3축 세트로 그룹화.

주요 연동 대상:
- `app.vibration_service`, `app.analysis_curves`, `app.ai.ai_service`, `app.workers.stats_worker`, NumPy.
"""

from __future__ import annotations

import re
from typing import Any

import numpy as np

# ADXL345/MEMS 샘플링 속도(Hz) <-> 레지스터 16진 코드 매핑 테이블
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
    """MAC 주소 문자열의 공백을 제거하고 대문자로 정규화한다."""
    return str(value or "").strip().upper()


def unescape_bytes(data: bytes) -> bytes:
    """HDLC 스타일 프레임 이스케이프 시퀀스를 원래 바이트열로 복원한다.

    복원 규칙: `0x7D 0x5E` -> `0x7E`(프레임 경계), `0x7D 0x5D` -> `0x7D`(이스케이프 문자).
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
    """센서 종류와 원본 샘플레이트 값(Hz 또는 ADXL 레지스터 코드)을 실제 Hz 실수로 변환한다.

    Args:
        sensor_kind: `'ADXL'` 또는 `'PIEZO'`.
        value: DB/프레임의 샘플레이트 값(예: `'0x0F'`, `'0F'`, `15`, `3200`, `25600`).
        default_rate: 값이 비어 있거나 파싱 실패 시 반환할 기본 주파수(Hz).

    Returns:
        정규화된 샘플링 주파수(Hz).
    """
    try:
        if value in (None, ""):
            return float(default_rate)
        s = str(value).strip()
        if not s:
            return float(default_rate)
        if str(sensor_kind).upper() == "ADXL":
            # '0x08'~'0x0F', 2자리 HEX('08'~'0F'), 또는 정수 코드(8~15) 형태를 Hz로 매핑한다.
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
    """진동 HEX 문자열을 빅엔디안 signed int16 샘플 배열(Count)과 샘플링 주파수(Hz)로 디코딩한다.

    Args:
        sensor_kind: `'ADXL'` 또는 `'PIEZO'`.
        sensor_hex: 16진 페이로드 문자열(공백 허용).
        sample_rate_val: 샘플레이트(Hz 또는 ADXL 코드). 미지정 시 ADXL=3200 Hz, PIEZO=25600 Hz.
        num_samples: 기대 샘플 개수(지정 시 바이트 길이 일치 여부 검증).
        new_protocol: 신형 프로토콜 여부. 구형 PIEZO(`False`)인 경우 바이트 언이스케이프를 수행한다.

    Returns:
        `(samples[float64, Count 단위], fs[Hz])` 튜플.
    """
    cleaned = "".join(str(sensor_hex or "").split())
    if not cleaned or len(cleaned) % 2:
        raise ValueError(f"{sensor_kind} sensorData HEX 길이 오류")
    raw = bytes.fromhex(cleaned)
    kind = str(sensor_kind or "ADXL").upper()
    # 구형 PIEZO 프레임은 0x7D 이스케이프가 포함되어 있으므로 먼저 복원한다.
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
    # 각 샘플은 2바이트 빅엔디안 부호 있는 정수(>i2, 원시 ADC Count)이다.
    samples = np.frombuffer(restored, dtype=">i2").astype(np.float64)
    default_fs = 3200.0 if kind == "ADXL" else 25600.0
    fs = normalize_sample_rate(kind, sample_rate_val, default_fs)
    return samples, float(fs)


def decode_ultrasonic_hex(sensor_hex: str) -> tuple[np.ndarray, np.ndarray, dict[str, Any]]:
    """초음파 H 프레임 HEX 문자열을 320빈 크기 배열, 주파수(kHz) 배열, 메타정보로 디코딩한다.

    프레임 구조(총 1292바이트):
    - 0~11바이트: 헤더 (`raw[8]` = 시작 주파수 kHz, `raw[9]` = 빈 간격 Hz)
    - 12~1291바이트: 320개 리틀엔디안 `float32` 스펙트럼 진폭(M)

    Args:
        sensor_hex: 초음파 H 프레임 16진 문자열.

    Returns:
        `(amplitude[320, float64], freq_khz[320, float64], meta)` 튜플.
    """
    cleaned = "".join(str(sensor_hex or "").split())
    if not cleaned or len(cleaned) % 2:
        raise ValueError("ULTRASONIC sensorData HEX 길이 오류")
    raw_input = bytes.fromhex(cleaned)
    # 정상 H 프레임 길이 = 12바이트 헤더 + 320개 float32(4바이트) = 1292바이트
    expected = 12 + 320 * 4
    raw = raw_input if len(raw_input) == expected else unescape_bytes(raw_input)
    if len(raw) != expected:
        raise ValueError(f"초음파 H 프레임 {len(raw)}바이트 (정상 {expected}바이트)")
    start_khz = int(raw[8])
    step_hz = int(raw[9])
    if step_hz <= 0:
        raise ValueError(f"초음파 주파수 간격 오류: {step_hz} Hz")
    # 오프셋 12부터 320개 리틀엔디안 단정밀도 부동소수점(<f4) 스펙트럼 크기를 읽는다.
    amplitude = np.frombuffer(raw, dtype="<f4", count=320, offset=12).astype(np.float64, copy=True)
    if not np.all(np.isfinite(amplitude)):
        raise ValueError("초음파 주파수 값에 NaN/Inf가 포함되어 있습니다")
    # 시작 주파수(kHz)와 빈 간격(Hz -> kHz)으로 320개 주파수 축을 생성한다.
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
    """패킷 시퀀스 번호(`seq`)에서 하위 4비트(0~15) 값을 추출한다.

    정수 또는 16진 문자열('0x..' 포함)을 허용하며, 판별 불가 시 `None`을 반환한다.
    """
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
    """이전 패킷과 현재 패킷이 동일 ADXL 3축 세트(X -> Y -> Z)의 연속 패킷인지 판정한다.

    축 순서가 증가(`X < Y < Z`)하고 시퀀스 하위 4비트가 축 간격만큼 mod 16 증가할 때만 True.
    """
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
    """id 순으로 정렬된 ADXL 패킷 목록에서 X/Y/Z 3축이 모두 모인 완성 세트 목록을 추출한다.

    Args:
        rows: `axis`, `seq` 필드를 포함한 ADXL 패킷 행 리스트.

    Returns:
        `{"X": row_x, "Y": row_y, "Z": row_z}` 형태의 완성 세트 딕셔너리 리스트.
    """
    sets: list[dict[str, dict[str, Any]]] = []
    current: dict[str, dict[str, Any]] = {}
    last_axis: str | None = None
    last_low: int | None = None
    for row in rows:
        axis = str(row.get("axis") or "").strip().upper()
        low = seq_low(row.get("seq"))
        # 연속 세트 규칙이 깨지면 기존 누적 버킷을 마감하고 새 세트를 시작한다.
        if current and not continues_set(last_axis, last_low, axis, low):
            sets.append(current)
            current = {}
        if axis in ("X", "Y", "Z"):
            current[axis] = row
            last_axis, last_low = axis, low
    if current:
        sets.append(current)
    # X, Y, Z 세 축이 모두 존재하는 완전한 세트만 반환한다.
    return [item for item in sets if all(a in item for a in ("X", "Y", "Z"))]
