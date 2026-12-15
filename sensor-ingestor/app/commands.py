"""진동(PIEZO·ADXL) 및 초음파(MODE 0/1) 센서 명령 검증·생성 및 다중 MAC 병렬 PUBACK 전송.

보완사항 1.6 · 2.6 반영:
- 진동·초음파 모두 최대 100대 다중 MAC 명령 지원.
- 모든 대상 MAC에 publish()를 먼저 병렬 송신한 뒤, 단일 15초 마감(deadline) 내에
  모든 PUBACK을 동시 대기하여 MAC별 결과 [{mac, ok, error}]를 반환한다.
"""

from __future__ import annotations

import json
import re
import time
from typing import Any

import paho.mqtt.client as mqtt

from app.decode import ADXL_PROFILE_MAP, ADXL_RATE_TO_CODE, PIEZO_PROFILE_MAP

COMMAND_QOS = 1
COMMAND_MAX_BYTES = 1024
DEFAULT_SUBSCRIBE_QOS = 1
MAX_COMMAND_MACS = 100

CUSTOM_COUNT_RANGE = (16, 65536)
CUSTOM_PIEZO_RATE_RANGE = (1, 102400)
ULTRASONIC_MODES = {"0": "운영", "1": "데이터 수집"}
ULTRASONIC_MIN_RUN_PERIOD = 60

_MAC_PLAIN = re.compile(r"[0-9A-Fa-f]{12}")
_MAC_SEPARATED = re.compile(r"[0-9A-Fa-f]{2}([:-])[0-9A-Fa-f]{2}(?:\1[0-9A-Fa-f]{2}){4}")


def subscribe_qos(value: Any, default: int = DEFAULT_SUBSCRIBE_QOS) -> int:
    if value is None or str(value).strip() == "":
        return int(default)
    try:
        qos = int(str(value).strip())
    except ValueError:
        raise ValueError("QoS는 0, 1, 2 중 하나여야 합니다") from None
    if qos not in (0, 1, 2):
        raise ValueError("QoS는 0, 1, 2 중 하나여야 합니다")
    return qos


def command_text(payload: dict[str, Any]) -> str:
    text = json.dumps(payload, ensure_ascii=False, separators=(",", ":"))
    if len(text.encode("utf-8")) + 1 > COMMAND_MAX_BYTES:
        raise ValueError(f"센서 명령은 CR 포함 {COMMAND_MAX_BYTES}바이트 이하여야 합니다")
    return text


def normalize_command_macs(values: Any) -> list[str]:
    """명령 대상 MAC 목록 정규화 (중복 제거, 12자리 HEX는 대문자, 최대 100대 검증)."""
    out: list[str] = []
    for item in values or []:
        text = str(item or "").strip()
        if not text:
            continue
        if _MAC_PLAIN.fullmatch(text) or _MAC_SEPARATED.fullmatch(text):
            text = text.replace(":", "").replace("-", "").upper()
        else:
            text = text.upper()
        if text not in out:
            out.append(text)
    if not out:
        raise ValueError("명령을 보낼 대상 MAC이 필요합니다")
    if len(out) > MAX_COMMAND_MACS:
        raise ValueError(f"명령은 한 번에 최대 {MAX_COMMAND_MACS}대까지 보낼 수 있습니다")
    return out


def custom_profile(sensor: str, rate: Any, count: Any) -> tuple[str, str]:
    rate_text = str(rate if rate is not None else "").strip()
    count_text = str(count if count is not None else "").strip()
    if not rate_text.isdigit() or not count_text.isdigit():
        raise ValueError("직접 입력 Fs와 N은 양의 정수여야 합니다")
    rate_value, count_value = int(rate_text), int(count_text)
    low, high = CUSTOM_COUNT_RANGE
    if not low <= count_value <= high:
        raise ValueError(f"직접 입력 N은 {low}~{high} 사이여야 합니다")
    if str(sensor).upper() == "PIEZO":
        low, high = CUSTOM_PIEZO_RATE_RANGE
        if not low <= rate_value <= high:
            raise ValueError(f"PIEZO Fs는 {low}~{high} Hz 사이여야 합니다")
    elif str(rate_value) not in ADXL_RATE_TO_CODE:
        allowed = ", ".join(ADXL_RATE_TO_CODE)
        raise ValueError(f"MEMS Fs는 센서 코드가 있는 값만 됩니다: {allowed} Hz")
    return str(rate_value), str(count_value)


def ultrasonic_config(mode: Any, commpath: Any = "0", period: Any = "600") -> dict[str, Any]:
    code = str(mode if mode is not None else "").strip()
    if code == "2":
        raise ValueError("초음파 MODE 2(시리얼 전용)는 서버에서 보내지 않습니다")
    if code not in ULTRASONIC_MODES:
        raise ValueError("초음파 MODE는 0(운영) 또는 1(데이터 수집)이어야 합니다")
    text = str(period if period is not None else "").strip()
    if not text.isdigit():
        raise ValueError("초음파 SENSING_PERIOD는 0 이상의 정수(초)여야 합니다")
    value = int(text)
    if code == "0" and value < ULTRASONIC_MIN_RUN_PERIOD:
        raise ValueError(f"초음파 운영 모드(MODE 0)는 주기 {ULTRASONIC_MIN_RUN_PERIOD}초(1분) 이상만 보낼 수 있습니다")
    payload: dict[str, Any] = {"MODE": int(code)}
    if code == "1":
        path = str(commpath if commpath is not None else "").strip()
        if path not in ("0", "1"):
            raise ValueError("초음파 COMMPATH는 0(MQTT) 또는 1(MQTT + 시리얼)이어야 합니다")
        payload["COMMPATH"] = path
    payload["SENSING_PERIOD"] = str(value)
    return payload


def checked_sensor_type(sensor: str, sensor_type: Any) -> str:
    code = str(sensor_type if sensor_type is not None else "").strip()
    if code == "0":
        raise ValueError("SENSORTYPE 0은 STOP 버튼을 쓰세요(STOP -> retain 삭제 -> normal 3단계)")
    if code not in ("1", "2", "3", "4"):
        raise ValueError("센서 타입은 1~4 중 하나여야 합니다")
    kind = str(sensor or "").strip().upper()
    expected = "PIEZO" if code in ("1", "3") else "ADXL"
    if kind != expected:
        raise ValueError(f"센서 종류({kind})와 SENSORTYPE={code}가 다릅니다")
    return code


def build_vibration_config(
    sensor: str,
    period: Any,
    profile: str | tuple[str, str],
    *,
    stop: bool = False,
    sensor_type: Any = None,
    g_range: Any = "16",
    piezo_gain: Any = "30",
) -> dict[str, Any]:
    code = str(sensor_type).strip() if sensor_type is not None else ""
    if stop or code == "0":
        return {"COMMPATH": "0", "SENSORTYPE": "0"}
    if code not in ("1", "2", "3", "4"):
        code = "1" if str(sensor).upper() == "PIEZO" else "2"
    try:
        if isinstance(period, bool):
            raise ValueError
        if isinstance(period, float):
            if not period.is_integer():
                raise ValueError
            period = int(period)
        period_value = int(str(period).strip())
    except (TypeError, ValueError):
        raise ValueError("측정 주기는 0 이상의 정수(초)여야 합니다") from None
    if period_value < 0:
        raise ValueError("측정 주기는 0 이상의 정수(초)여야 합니다")

    payload: dict[str, Any] = {"COMMPATH": "0", "SENSORTYPE": code, "SENSING_PERIOD": str(period_value)}
    if code in ("1", "3"):
        rate, count = profile if isinstance(profile, tuple) else PIEZO_PROFILE_MAP[profile]
        gain = str(piezo_gain).strip()
        if not gain.isdigit():
            raise ValueError("PIEZO_GAIN은 0 이상의 정수여야 합니다")
        payload.update({"PIEZO_SAMPLE_RATE": rate, "PIEZO_SAMPLE_COUNT": count, "PIEZO_GAIN": gain})
        return payload

    rate, count = profile if isinstance(profile, tuple) else ADXL_PROFILE_MAP[profile]
    sample_code = ADXL_RATE_TO_CODE.get(str(rate))
    if not sample_code:
        raise ValueError(f"ADXL Sample Rate 코드 변환 실패: {rate}")
    if str(sample_code).lower().startswith("0x"):
        sample_code = str(sample_code)[2:]
    ranges = {"2": "0", "4": "1", "8": "2", "16": "3"}
    chosen = str(g_range).strip()
    if chosen not in ranges:
        raise ValueError("MEMS G Range는 2, 4, 8, 16 중 선택하세요")
    payload.update({"MEMS_SAMPLE_RATE": sample_code, "MEMS_SAMPLE_COUNT": count, "MEMS_G_RANGE": ranges[chosen]})
    return payload


def is_collect_mode(obj: Any) -> bool:
    return isinstance(obj, dict) and str(obj.get("MODE", "")).strip() == "1"


def publish_parallel_puback(
    client: mqtt.Client,
    macs: list[str],
    body: bytes,
    *,
    qos: int,
    retain: bool,
    wait_puback: bool,
    deadline_monotonic: float,
) -> list[dict[str, Any]]:
    """대상 MAC 전체에 publish()를 먼저 병렬 송신하고, 단일 마감 시각까지 모든 PUBACK을 대기한다."""
    in_flight: list[tuple[str, mqtt.MQTTMessageInfo | None, str]] = []

    for mac in macs:
        try:
            info = client.publish(f"S/{mac}", body, qos=qos, retain=retain)
            if info.rc != mqtt.MQTT_ERR_SUCCESS:
                in_flight.append((mac, None, f"publish 실패 rc={info.rc}"))
            else:
                in_flight.append((mac, info, ""))
        except Exception as exc:
            in_flight.append((mac, None, str(exc)))

    results: list[dict[str, Any]] = []
    for mac, info, err in in_flight:
        if info is None:
            results.append({"mac": mac, "ok": False, "error": err})
            continue
        if not wait_puback or qos == 0:
            results.append({"mac": mac, "ok": True, "error": ""})
            continue
        remaining = max(0.0, deadline_monotonic - time.monotonic())
        try:
            if not info.is_published():
                if remaining > 0:
                    info.wait_for_publish(timeout=remaining)
            if info.is_published():
                results.append({"mac": mac, "ok": True, "error": ""})
            else:
                results.append({"mac": mac, "ok": False, "error": "PUBACK 시간 초과"})
        except Exception as exc:
            results.append({"mac": mac, "ok": False, "error": f"PUBACK 대기 실패: {exc}"})

    return results
