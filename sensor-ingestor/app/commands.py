"""진동(PIEZO·ADXL) 및 초음파(MODE 0/1) 센서 명령 검증·생성 및 다중 MAC 병렬 PUBACK 전송 모듈.

역할 및 책임:
- 진동(PIEZO/ADXL) 및 초음파 센서의 명령 파라미터(주기, 샘플링 프로필, G-Range, Gain, MODE, COMMPATH)와
  명령 바이트 길이(CR 포함 최대 1,024바이트)를 검증하고 JSON 페이로드를 구성한다.
- 최대 100대의 대상 MAC 주소를 정규화하고, `S/<MAC>` 토픽으로 병렬 발행(`publish()`) 후
  단일 마감 시각(`deadline_monotonic`, 기본 15초) 내에 모든 PUBACK을 동시 대기해 MAC별 결과를 반환한다.

주요 연동 대상:
- `paho.mqtt.client`(MQTT 발행/PUBACK 대기), `app.decode`(샘플링 프로필·ADXL 코드 맵),
  `app.ingestor_service`, `app.main`(명령 실행 및 미리보기).
"""

from __future__ import annotations

import json
import re
import time
from typing import Any

import paho.mqtt.client as mqtt

from app.decode import ADXL_PROFILE_MAP, ADXL_RATE_TO_CODE, PIEZO_PROFILE_MAP

# 센서 설정 명령 발행 시 기본 MQTT QoS(최소 1회 전달 + PUBACK 확인)
COMMAND_QOS = 1
# 센서 펌웨어 수신 버퍼 제한(끝 CR 1바이트 포함 1,024바이트 이하)
COMMAND_MAX_BYTES = 1024
DEFAULT_SUBSCRIBE_QOS = 1
# 1회 배치 명령으로 허용하는 최대 대상 MAC 수
MAX_COMMAND_MACS = 100

CUSTOM_COUNT_RANGE = (16, 65536)
CUSTOM_PIEZO_RATE_RANGE = (1, 102400)
ULTRASONIC_MODES = {"0": "운영", "1": "데이터 수집"}
# 초음파 운영 모드(MODE 0) 배터리 보호용 최소 측정 주기(초)
ULTRASONIC_MIN_RUN_PERIOD = 60

_MAC_PLAIN = re.compile(r"[0-9A-Fa-f]{12}")
_MAC_SEPARATED = re.compile(r"[0-9A-Fa-f]{2}([:-])[0-9A-Fa-f]{2}(?:\1[0-9A-Fa-f]{2}){4}")


def subscribe_qos(value: Any, default: int = DEFAULT_SUBSCRIBE_QOS) -> int:
    """MQTT 구독 QoS 입력값(0/1/2)을 정수로 파싱·검증한다.

    Args:
        value: 요청된 QoS 값(None/빈 문자열이면 `default` 사용).
        default: 미지정 시 사용할 기본 QoS(기본 1).

    Returns:
        검증된 QoS 정수(`0`, `1`, `2` 중 하나).

    Raises:
        ValueError: 정수가 아니거나 0~2 범위 밖인 경우.
    """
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
    """센서 명령 dict를 공백 없는 JSON 문자열로 직렬화하고 최대 바이트 한도를 검증한다.

    Args:
        payload: MQTT `S/<MAC>` 토픽에 전송할 명령 페이로드 dict.

    Returns:
        UTF-8 기준 CR 포함 `COMMAND_MAX_BYTES`(1024B) 이하인 JSON 문자열.

    Raises:
        ValueError: 직렬화 결과가 1024바이트(CR 포함)를 초과할 때.
    """
    text = json.dumps(payload, ensure_ascii=False, separators=(",", ":"))
    # 센서 펌웨어 파서가 개행/CR(\r) 1바이트를 포함해 버퍼를 잡으므로 +1 기준 검사
    if len(text.encode("utf-8")) + 1 > COMMAND_MAX_BYTES:
        raise ValueError(f"센서 명령은 CR 포함 {COMMAND_MAX_BYTES}바이트 이하여야 합니다")
    return text


def normalize_command_macs(values: Any) -> list[str]:
    """명령 대상 MAC 목록을 정규화·중복 제거하고 최대 100대 제한을 검증한다.

    콜론(`:`)이나 하이픈(`-`)으로 구분된 12자리 HEX MAC은 구분자를 제거한 대문자 12자리로 통일한다.

    Args:
        values: MAC 문자열 이터러블.

    Returns:
        입력 순서를 유지하며 중복이 제거된 정규화 MAC 리스트.

    Raises:
        ValueError: 유효한 MAC이 0개이거나 `MAX_COMMAND_MACS`(100)를 초과할 때.
    """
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
    """사용자가 직접 입력한 진동 샘플링 주파수(Fs)와 샘플 개수(N)의 유효 범위를 검증한다.

    Args:
        sensor: 센서 종류(`'PIEZO'` 또는 `'ADXL'`).
        rate: 샘플링 주파수(Hz) 입력값.
        count: 샘플 수(N) 입력값.

    Returns:
        `(rate_str, count_str)` 문자열 튜플.

    Raises:
        ValueError: 양의 정수가 아니거나 센서별 허용 범위/ADXL 지원 코드 밖인 경우.
    """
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
        # ADXL MEMS 센서는 레지스터 코드가 정의된 이산 주파수만 지원
        allowed = ", ".join(ADXL_RATE_TO_CODE)
        raise ValueError(f"MEMS Fs는 센서 코드가 있는 값만 됩니다: {allowed} Hz")
    return str(rate_value), str(count_value)


def ultrasonic_config(mode: Any, commpath: Any = "0", period: Any = "600") -> dict[str, Any]:
    """초음파 센서 제어 명령(MODE 0 운영 / MODE 1 데이터 수집) JSON 페이로드를 검증·생성한다.

    MODE 2(시리얼 전용)는 원격 MQTT로 보내면 통신이 끊기므로 서버에서 차단하며,
    MODE 0(운영)은 최소 60초 주기를 강제한다.

    Args:
        mode: 초음파 동작 모드(`0` 또는 `1`).
        commpath: MODE 1일 때 통신 경로(`'0'`=MQTT, `'1'`=MQTT+시리얼).
        period: 측정 주기(초, 0 이상의 정수).

    Returns:
        센서 전송용 초음파 설정 dict(`MODE`, `SENSING_PERIOD`, 선택적 `COMMPATH`).

    Raises:
        ValueError: 허용되지 않는 MODE, COMMPATH, 또는 주기 위반 시.
    """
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
    # COMMPATH 필드는 데이터 수집 모드(MODE 1) 프로토콜에서만 포함
    if code == "1":
        path = str(commpath if commpath is not None else "").strip()
        if path not in ("0", "1"):
            raise ValueError("초음파 COMMPATH는 0(MQTT) 또는 1(MQTT + 시리얼)이어야 합니다")
        payload["COMMPATH"] = path
    payload["SENSING_PERIOD"] = str(value)
    return payload


def checked_sensor_type(sensor: str, sensor_type: Any) -> str:
    """진동 센서 종류(`PIEZO`/`ADXL`)와 `SENSORTYPE`(1~4) 코드 간 정합성을 검증한다.

    `SENSORTYPE`: 1=PIEZO normal, 2=ADXL normal, 3=PIEZO collection, 4=ADXL collection.
    `0`(STOP)은 3단계 STOP 절차 전용이므로 일반 적용 경로에서 거부한다.

    Args:
        sensor: 센서 종류(`'PIEZO'` 또는 `'ADXL'`).
        sensor_type: 요청된 `SENSORTYPE` 코드.

    Returns:
        검증된 `SENSORTYPE` 문자열(`'1'`~`'4'`).

    Raises:
        ValueError: 코드가 0이거나 범위 밖이거나 센서 종류와 일치하지 않을 때.
    """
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
    """진동(PIEZO·ADXL) 센서 제어 명령 페이로드를 구성한다.

    Args:
        sensor: 센서 종류(`'PIEZO'` 또는 `'ADXL'`).
        period: 측정 주기(초, 0 이상 정수).
        profile: 사전 정의 프로필 라벨 문자열 또는 `(rate, count)` 튜플.
        stop: True이면 STOP 전용 페이로드(`COMMPATH=0, SENSORTYPE=0`) 반환.
        sensor_type: 명시적 `SENSORTYPE`(`'0'`~`'4'`). 미지정 시 센서별 기본 normal 코드 사용.
        g_range: ADXL 측정 범위(`'2'`, `'4'`, `'8'`, `'16'` g).
        piezo_gain: PIEZO 증폭 이득(0 이상 정수 문자열).

    Returns:
        센서 펌웨어 프로토콜 규격에 맞춘 설정 dict.

    Raises:
        ValueError: 주기, PIEZO_GAIN, ADXL 샘플 레이트 코드, G-Range가 유효하지 않을 때.
    """
    code = str(sensor_type).strip() if sensor_type is not None else ""
    if stop or code == "0":
        return {"COMMPATH": "0", "SENSORTYPE": "0"}
    if code not in ("1", "2", "3", "4"):
        code = "1" if str(sensor).upper() == "PIEZO" else "2"
    try:
        # Python에서 bool은 int의 하위 타입이므로 명시적으로 거부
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
    # PIEZO(1: normal, 3: collection) 명령 페이로드 구성
    if code in ("1", "3"):
        rate, count = profile if isinstance(profile, tuple) else PIEZO_PROFILE_MAP[profile]
        gain = str(piezo_gain).strip()
        if not gain.isdigit():
            raise ValueError("PIEZO_GAIN은 0 이상의 정수여야 합니다")
        payload.update({"PIEZO_SAMPLE_RATE": rate, "PIEZO_SAMPLE_COUNT": count, "PIEZO_GAIN": gain})
        return payload

    # ADXL MEMS(2: normal, 4: collection) 명령 페이로드 구성: Hz -> 2자리 HEX 레지스터 코드 변환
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
    """설정 JSON 객체가 초음파 데이터 수집 모드(`MODE == 1`)인지 판별한다."""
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
    """대상 MAC 전체에 MQTT `publish()`를 먼저 병렬 송신하고 단일 마감 시각까지 PUBACK을 대기한다.

    MAC마다 순차적으로 타임아웃을 기다리면 100대 전송 시 최대 100×15초가 걸리는 문제를 막기 위해,
    모든 패킷을 먼저 in-flight로 띄운 뒤 공통 `deadline_monotonic` 남은 시간 내에서 일괄 확인한다.

    Args:
        client: 연결된 Paho MQTT 클라이언트.
        macs: 정규화된 대상 MAC 목록.
        body: 전송할 페이로드 바이트(retain 삭제 시 `b""`).
        qos: MQTT 발행 QoS(0/1/2).
        retain: 브로커 retain 플래그 여부.
        wait_puback: True이고 `qos > 0`이면 브로커 PUBACK 수신까지 대기.
        deadline_monotonic: `time.monotonic()` 기준 전체 명령 완료 마감 시각.

    Returns:
        입력 MAC 순서와 일치하는 `[{"mac": str, "ok": bool, "error": str}, ...]` 결과 목록.

    Side Effects:
        각 MAC의 `S/<MAC>` 토픽으로 MQTT 메시지를 발행한다.
    """
    in_flight: list[tuple[str, mqtt.MQTTMessageInfo | None, str]] = []

    # 1단계: 모든 대상 MAC에 논블로킹 publish()를 먼저 송신해 네트워크 왕복을 중첩(병렬화)
    for mac in macs:
        try:
            info = client.publish(f"S/{mac}", body, qos=qos, retain=retain)
            if info.rc != mqtt.MQTT_ERR_SUCCESS:
                in_flight.append((mac, None, f"publish 실패 rc={info.rc}"))
            else:
                in_flight.append((mac, info, ""))
        except Exception as exc:
            in_flight.append((mac, None, str(exc)))

    # 2단계: 단일 deadline을 공유하며 in-flight 메시지의 PUBACK 완료 여부를 차례로 수집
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
