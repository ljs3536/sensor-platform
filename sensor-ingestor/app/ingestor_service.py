"""통합 MQTT 수신·제어 핵심 서비스 모듈: 진동(PIEZO·ADXL) + 초음파(ULTRASONIC) 수집·디코드·명령·상태 제공.

역할 및 책임:
- Paho MQTT 클라이언트 생명주기(고정 `client_id` 영구 세션, 1~30초 지수 백오프 자동 재연결,
  `V/#`, `D/#`, `S/#` 구독 및 브로커 retain 재동기화)를 관리한다.
- 수신 JSON 패킷을 초음파/진동으로 분류·프로토콜 점검·디코딩해 인메모리 최신 프레임 캐시(DB 순단 중
  모니터링 유지), `CsvWriter`, `DbWriter` 단일 쓰기 큐로 분배한다.
- 초음파 `MODE 1`(데이터 수집) retain 명령을 센서 데이터 2건 수신 확인 후 자동 삭제하고,
  진동 STOP 3단계(`STOP retain -> retain 삭제 -> normal retain`) 및 최대 100대 다중 MAC 병렬 PUBACK 명령을 실행한다.
- 내부 HTTP API(`/internal/ingestor/state`, `/health/ready`)용 스냅샷(초음파 원시 HEX·진동 최신 프레임)을 만든다.
  dB 환산·다운샘플링은 Spring(Java DSP)이 한다.

주요 연동 대상:
- MQTT 브로커(`paho.mqtt.client`), `app.db_writer`, `app.csv_writer`, `app.commands`, `app.decode`,
  `app.live_push`, `app.config`, `app.main`.
"""

from __future__ import annotations

import json
import logging
import socket
import threading
import time
import uuid
from collections import deque
from datetime import datetime
from typing import Any

import numpy as np
import paho.mqtt.client as mqtt

from app.commands import (
    COMMAND_QOS,
    DEFAULT_SUBSCRIBE_QOS,
    build_vibration_config,
    checked_sensor_type,
    command_text,
    custom_profile,
    is_collect_mode,
    normalize_command_macs,
    publish_parallel_puback,
    subscribe_qos,
    ultrasonic_config,
)
from app.config import Settings, format_dt_ms, now_kst
from app.csv_writer import CsvWriter
from app.db_writer import DbWriter
from app.live_push import LivePusher
from app.decode import (
    ADXL_PROFILE_LABELS,
    PIEZO_PROFILE_LABELS,
    classify_ultrasonic,
    classify_vibration,
    decode_piezo_samples,
    decode_ultrasonic_samples,
    decode_vibration_samples,
    inspect_vibration_protocol,
    normalize_mac,
    normalize_sample_rate,
)

logger = logging.getLogger("sensor_ingestor.service")

# 초음파 MODE 1(데이터 수집) retain을 자동 삭제하기 전 필요한 센서 데이터 확인 건수
COLLECT_CONFIRM_PACKETS = 2
# MariaDB app_setting에 초음파 수집 retain 대기 목록을 영속화하는 키
COLLECT_PENDING_KEY = "ultra_collect_pending"
# 로그 문자열 요약 시 제외할 대용량/중복 키
LOG_SKIP_KEYS = ("sensorData", "dvicMacAddr")


def _make_mqtt_client(client_id: str, clean_session: bool = False) -> mqtt.Client:
    """Paho MQTT 1.x/2.x 호환 클라이언트를 생성한다.

    `clean_session=False` + 고정 `client_id` 조합이면 ingestor 재기동 중 도착한 QoS1 메시지를
    브로커가 영구 세션 큐에 보관했다가 재접속 시 전달한다.
    """
    try:
        return mqtt.Client(
            callback_api_version=mqtt.CallbackAPIVersion.VERSION2,
            client_id=client_id,
            clean_session=clean_session,
        )
    except (TypeError, AttributeError):
        return mqtt.Client(client_id=client_id, clean_session=clean_session)


def _packet_fields_text(obj: dict[str, Any]) -> str:
    """수신 로그(진동·초음파)에 함께 출력할 부가 메타 필드(`sensorData`·`dvicMacAddr` 제외)를 40자 제한 요약 문자열로 만든다."""
    parts: list[str] = []
    for key, value in obj.items():
        if key in LOG_SKIP_KEYS:
            continue
        text = json.dumps(value, ensure_ascii=False) if isinstance(value, (dict, list)) else str(value)
        if len(text) > 40:
            text = text[:40] + "…"
        parts.append(f"{key}={text}")
    return " ".join(parts)


def _topic_mac(topic: str) -> str:
    """토픽 마지막 단계(`D/<MAC>`, `S/<MAC>` 등)를 추출해 구조화 로그의 `mac` 태그로 정규화한다.

    MAC이 들어 있는 토픽 문자열을 공용 로그(`mac=""`)로 남기면 Spring이 비관리자 화면에서 걸러내지 못해
    할당되지 않은 센서 MAC이 노출된다. MAC으로 태그하면 허용 MAC 사용자에게만 보인다.
    """
    parts = [p for p in str(topic or "").split("/") if p]
    return normalize_mac(parts[-1]) if len(parts) >= 2 else ""


class IngestorService:
    """진동(PIEZO·ADXL)·초음파(ULTRASONIC) 통합 MQTT 수신·명령 제어·실시간 상태 스냅샷 서비스."""

    def __init__(
        self, settings: Settings, db_writer: DbWriter, csv_writer: CsvWriter, live: LivePusher | None = None
    ) -> None:
        """서비스 상태 캐시, 스레드 잠금, 초음파 dB 기본 보정 설정을 초기화한다.

        Args:
            settings: 환경 설정 `Settings`.
            db_writer: 단일 쓰기 큐 `DbWriter`.
            csv_writer: 비동기 CSV 기록기 `CsvWriter`.
        """
        self.settings = settings
        self.db = db_writer
        self.csv = csv_writer
        # 실시간 모니터 이벤트를 Spring으로 밀어 보내는 비동기 브리지(없으면 아무 것도 안 함)
        self.live = live or LivePusher("", "")

        self.lock = threading.Lock()
        self._conn_lock = threading.Lock()
        self._log_lock = threading.Lock()
        self._collect_lock = threading.Lock()
        self._db_cfg_lock = threading.Lock()

        self.client: mqtt.Client | None = None
        self.logs: deque[dict[str, str]] = deque(maxlen=300)
        self.messages = 0

        # 최신 프레임 메모리 캐시 (DB 순단 중에도 실시간 모니터 동작)
        # 초음파: mac -> {"x": np.ndarray, "y": np.ndarray, "received_at": str}
        self.ultra_records: dict[str, dict[str, Any]] = {}
        # 진동: mac -> {axis -> {"sensor_type", "axis", "fs", "sample_rate_code", "sample_count", "sensor_data_hex", "new_protocol", "received_at"}}
        self.vibe_records: dict[str, dict[str, dict[str, Any]]] = {}
        self.latest_kind_by_mac: dict[str, str] = {}

        self.devices: list[str] = []
        self.device_stats: dict[str, dict[str, Any]] = {}
        self.latest_device = ""

        self.configs: dict[str, dict[str, Any]] = {}
        self.config_times: dict[str, str] = {}
        self.retain_state: dict[str, dict[str, str]] = {}
        self.connected_at = ""

        self.connected = False
        self.mode = ""
        self.origin = ""
        self.host = "127.0.0.1"
        self.port = 1883
        self.topic = "V/#,D/#"
        self.qos = DEFAULT_SUBSCRIBE_QOS
        self._topics: list[str] = []

        self._clearing: set[str] = set()
        self._collect: dict[str, dict[str, Any]] = {}

    # ---------------- 초기화 / 종료 ----------------
    def startup(self) -> None:
        """기동 시 DB 설정(ultra_collect_pending, mqtt auto_connect)을 로드한다."""
        try:
            saved = self.db.get_setting(COLLECT_PENDING_KEY) or {}
            if isinstance(saved, dict):
                with self._collect_lock:
                    self._collect = {normalize_mac(k): dict(v) for k, v in saved.items() if isinstance(v, dict)}
        except Exception as exc:
            self.log(f"수집 retain 대기 목록 초기 로드 건너뜀: {exc}", level="WARN")

        if self.settings.auto_connect_enabled:
            try:
                self.auto_connect()
            except Exception as exc:
                self.log(f"MQTT 자동 연결 초기화 실패: {exc}", level="WARN")

    def shutdown(self) -> None:
        """SIGTERM 등 종료 시 MQTT 해제 -> CSV 플러시 -> DB 큐 드레인/스풀."""
        self.log("sensor-ingestor 정상 종료 시작", level="INFO")
        self.disconnect()
        self.live.stop()
        self.csv.shutdown(timeout=5.0)
        self.db.shutdown(timeout=10.0)

    # ---------------- 구조화 로그 (API 1.5 / 2.2: {at, mac, level, text}) ----------------
    def log(self, text: str, mac: str = "", level: str = "INFO") -> None:
        """KST 시각·MAC 태그·레벨을 포함한 구조화 로그 항목을 메모리 링버퍼(최대 300건)에 추가한다."""
        entry = {
            "at": now_kst().strftime("%H:%M:%S"),
            "mac": normalize_mac(mac) if mac else "",
            "level": str(level or "INFO").upper(),
            "text": str(text),
        }
        with self._log_lock:
            self.logs.append(entry)
        self.live.emit({"type": "log", **entry})

    def clear_logs(self) -> None:
        """메모리 구조화 로그 버퍼를 초기화하고 삭제 이력 1건을 남긴다."""
        with self._log_lock:
            self.logs.clear()
        self.log("로그를 지웠습니다", level="INFO")

    def _emit_broker(self) -> None:
        """브로커 연결 상태 변경 이벤트. 화면은 이 이벤트를 받으면 전체 스냅샷을 다시 받는다."""
        self.live.emit(
            {
                "type": "broker",
                "connected": self.connected,
                "active": self.client is not None,
                "mode": self.mode,
                "host": self.host,
                "port": self.port,
                "topic": self.topic,
                "qos": self.qos,
            }
        )

    # ---------------- MQTT 연결 관리 ----------------
    def _set_retain_locked(self, mac: str, state: str, how: str) -> None:
        """`self.lock` 보유 상태에서 특정 MAC의 브로커 retain 상태(`present`/`deleted`)를 갱신한다."""
        self.retain_state[mac] = {
            "state": state,
            "at": now_kst().strftime("%m-%d %H:%M:%S"),
            "how": how,
        }

    def connect_mqtt(
        self,
        host: str,
        port: int,
        topic: str,
        *,
        csv_enabled: bool = True,
        background: bool = False,
        origin: str = "manual",
        qos: int = DEFAULT_SUBSCRIBE_QOS,
    ) -> None:
        """MQTT 브로커에 연결하고 네트워크 루프 및 CSV 세션을 시작한다.

        구독 토픽 목록에 `S/#`가 없으면 retain 설정 동기화를 위해 자동으로 포함한다.
        수동 연결(`background=False`)은 TCP 8초 사전 접속 확인 후 동기 연결하며,
        자동 연결(`background=True`)은 비동기 연결(`connect_async`)로 부팅 차단을 방지한다.

        Args:
            host: MQTT 브로커 호스트.
            port: MQTT 브로커 포트(1~65535).
            topic: 쉼표/세미콜론으로 구분된 구독 토픽 목록(기본 `'V/#,D/#'`).
            csv_enabled: 실시간 CSV 파일 백업 활성화 여부.
            background: True이면 `connect_async`로 비동기 연결.
            origin: 연결 출처(`'manual'` 또는 `'auto'`).
            qos: 구독 QoS(0/1/2).

        Side Effects:
            기존 MQTT 연결을 종료하고 새 Paho 네트워크 스레드 및 CSV 세션을 시작한다.
        """
        qos_val = subscribe_qos(qos)
        port_int = int(port)
        if not (1 <= port_int <= 65535):
            raise ValueError("포트는 1~65535 사이여야 합니다")

        with self._conn_lock:
            self._disconnect_locked()
            # 고정 client_id + 영구 세션: ingestor 재기동·재배포 공백 동안 도착한 QoS1 메시지를 브로커가 보관
            # (clean_session=True로 운영하면 매번 고유 id를 써서 이전 세션과 충돌하지 않게 한다)
            if self.settings.mqtt_clean_session:
                client_id = f"{self.settings.mqtt_client_id}-{int(time.time())}-{uuid.uuid4().hex[:6]}"
            else:
                client_id = self.settings.mqtt_client_id
            client = _make_mqtt_client(client_id, clean_session=self.settings.mqtt_clean_session)
            client.on_message = self._on_message
            client.on_disconnect = self._on_disconnect
            client.on_connect = self._on_connect
            # 지수 백오프 1~30초 자동 재연결
            client.reconnect_delay_set(min_delay=1, max_delay=30)

            topics = [item.strip() for item in str(topic or "V/#,D/#").replace(";", ",").split(",") if item.strip()]
            if not topics:
                topics = ["V/#", "D/#"]
            # S/# 구독은 모든 장비의 retain 설정 및 외부 삭제 이벤트를 실시간 동기화하기 위해 필수
            if "S/#" not in topics:
                topics.append("S/#")
            self._topics = topics

            with self.lock:
                self.configs = {}
                self.config_times = {}
                self.retain_state = {}
                self.connected_at = ""

            self.client = client
            self.origin = origin
            self.host = str(host).strip()
            self.port = port_int
            self.topic = str(topic or "V/#,D/#").strip()
            self.qos = qos_val

            if background:
                client.connect_async(self.host, port_int, keepalive=30)
            else:
                try:
                    with socket.create_connection((self.host, port_int), timeout=8):
                        pass
                    client.connect(self.host, port_int, keepalive=30)
                except Exception:
                    self.client = None
                    self.origin = ""
                    raise

            client.loop_start()
            self.csv.enabled = bool(csv_enabled)
            folder = self.csv.start_session() if csv_enabled else None
            self.connected = not background
            self.mode = "MQTT"

        self.log(
            f"MQTT {'자동 ' if origin == 'auto' else ''}연결 {'시도 ' if background else ''}"
            f"{self.host}:{port_int} 구독={', '.join(self._topics)} QoS={qos_val}"
        )
        if folder:
            self.log(f"CSV 저장 시작 {folder}")
        self._emit_broker()

    def _on_connect(self, client: mqtt.Client, _userdata: Any, _flags: Any, reason_code: Any, *_rest: Any) -> None:
        """Paho MQTT 연결 완료 콜백: retain 캐시를 초기화하고 설정된 토픽들을 구독한다."""
        if client is not self.client:
            return
        failure = getattr(reason_code, "is_failure", None)
        if failure is None:
            try:
                failure = int(reason_code) != 0
            except Exception:
                failure = False
        if failure:
            self.log(f"MQTT 연결 거절 {reason_code}", level="ERROR")
            return
        # 브로커 재시작/재접속 시 retain 상태를 깨끗하게 초기화한 뒤 재구독해 retain 재동기화
        with self.lock:
            self.configs = {}
            self.config_times = {}
            self.retain_state = {}
            self.connected_at = now_kst().isoformat(timespec="seconds")
        client.subscribe([(item, self.qos) for item in self._topics])
        self.connected = True
        self.mode = "MQTT"
        self.log(f"MQTT 구독 {', '.join(self._topics)} QoS={self.qos}")
        self._emit_broker()

    def _on_disconnect(self, client: mqtt.Client, _userdata: Any, *args: Any) -> None:
        """Paho MQTT 연결 끊김 콜백: 연결 플래그를 내리고 자동 재연결 안내 로그를 남긴다."""
        if client is not self.client:
            return
        reason = args[1] if len(args) > 1 else (args[0] if args else "")
        self.connected = False
        self.log(f"MQTT 연결 끊김 {reason} (1~30초 백오프로 자동 재연결 시도)", level="WARN")
        self._emit_broker()

    def _disconnect_locked(self) -> None:
        """`_conn_lock` 보유 상태에서 MQTT 클라이언트 연결·루프와 CSV 세션을 안전하게 정리한다."""
        client = self.client
        self.client = None
        if client is not None:
            try:
                client.disconnect()
            except Exception:
                pass
            try:
                client.loop_stop()
            except Exception:
                pass
        self.csv.close_session()
        self.connected = False
        self.mode = ""
        self.origin = ""

    def disconnect(self) -> None:
        """MQTT 연결과 CSV 세션을 스레드 안전하게 종료한다."""
        with self._conn_lock:
            self._disconnect_locked()
        self._emit_broker()

    def remember_connection(
        self,
        host: str,
        port: int,
        topic: str,
        on: bool,
        csv: bool | None = None,
        qos: int | None = None,
    ) -> str:
        """현재 MQTT 연결 파라미터와 자동 연결 플래그(`auto`)를 `app_setting.mqtt`에 동기 저장한다.

        Returns:
            저장 성공 시 빈 문자열 `""`, DB 저장 실패 시 사용자 표시용 경고 메시지.
        """
        try:
            existing = self.db.get_setting("mqtt")
            cfg = dict(existing) if isinstance(existing, dict) else {}
        except Exception:
            cfg = {}
        if on:
            cfg.update(host=str(host), port=int(port), topic=str(topic))
        if csv is not None:
            cfg["csv"] = bool(csv)
        if qos is not None:
            cfg["qos"] = subscribe_qos(qos)
        cfg["auto"] = bool(on)
        try:
            self.db.save_setting("mqtt", cfg)
            return ""
        except Exception as exc:
            warning = f"MQTT 연결 설정을 DB에 저장하지 못했습니다: {exc}"
            self.log(warning, level="WARN")
            return warning

    def auto_connect(self) -> bool:
        """DB의 `app_setting.mqtt`에 `auto=True`가 저장되어 있으면 백그라운드 MQTT 자동 연결을 시작한다."""
        try:
            cfg = self.db.get_setting("mqtt") or {}
        except Exception:
            return False
        if not isinstance(cfg, dict) or not cfg.get("auto"):
            return False
        self.connect_mqtt(
            str(cfg.get("host") or "127.0.0.1"),
            int(cfg.get("port") or 1883),
            str(cfg.get("topic") or "V/#,D/#"),
            csv_enabled=bool(cfg.get("csv", True)),
            background=True,
            origin="auto",
            qos=subscribe_qos(cfg.get("qos")),
        )
        return True

    # ---------------- MQTT 메시지 수신 처리 ----------------
    def _on_message(self, client: mqtt.Client, _userdata: Any, msg: mqtt.MQTTMessage) -> None:
        """Paho MQTT 메시지 수신 콜백: `S/` 빈 retain 삭제, UTF-8 JSON 파싱, 예외 격리를 수행한다."""
        if client is not self.client:
            return
        with self.lock:
            self.messages += 1

        topic = str(msg.topic)
        # S/{MAC} 빈 메시지 = retain 삭제 확인
        if not msg.payload and topic.startswith("S/"):
            mac = normalize_mac(topic.split("/", 1)[1])
            with self.lock:
                self.configs.pop(mac, None)
                self.config_times.pop(mac, None)
                if self.retain_state.get(mac, {}).get("state") != "deleted":
                    self._set_retain_locked(mac, "deleted", "빈 메시지 수신(외부 삭제)")
            self._collect_cancel(mac, "retain 삭제 확인")
            self.log(f"설정 retain 삭제 수신 {topic}", mac=mac)
            self.live.emit({"type": "config", "mac": mac})
            return

        try:
            obj = json.loads(msg.payload.decode("utf-8"))
        except Exception:
            self.log(f"{topic} JSON 아님 ({len(msg.payload)} bytes)", mac=_topic_mac(topic), level="WARN")
            return

        if isinstance(obj, dict):
            try:
                self._handle_json_message(topic, obj)
            except Exception as exc:
                self.log(
                    f"수신 프레임 처리 오류 {topic}: {exc} (프레임 제외, 수신 계속)",
                    mac=_topic_mac(topic),
                    level="ERROR",
                )

    def _handle_json_message(self, topic: str, obj: dict[str, Any]) -> None:
        """파싱된 MQTT JSON 메시지를 설정(`S/`), 진동(PIEZO·ADXL), 초음파(ULTRASONIC) 경로로 분기 처리한다.

        Side Effects:
            최신 메모리 프레임 캐시 갱신, `CsvWriter`·`DbWriter` 비동기 제출,
            초음파 `MODE 1` retain 자동 삭제 카운트 증가를 수행한다.
        """
        now = now_kst()
        received_at = format_dt_ms(now)
        short_time = now.strftime("%m-%d %H:%M:%S")

        # 1) S/{MAC} 설정 토픽 처리
        if topic.startswith("S/"):
            mac = normalize_mac(topic.split("/", 1)[1])
            # CONFIG=? 질의 명령 자체는 설정 스냅샷으로 저장하지 않음
            if not mac or str(obj.get("CONFIG", "")).strip() == "?":
                return
            with self.lock:
                self.configs[mac] = obj
                self.config_times[mac] = short_time
                self._set_retain_locked(mac, "present", "S/# 수신")
                if mac not in self.devices:
                    self.devices.append(mac)
            self.log(f"설정 수신 S/{mac}", mac=mac)
            self.live.emit({"type": "config", "mac": mac})
            if "MODE" in obj or "SENSORTYPE" in obj:
                self.db.submit_sensor_config(mac, obj, "retain 수신", only_if_changed=True)
            # 초음파 MODE 1 retain이 관측되면 2패킷 확인 후 자동 삭제 감시를 시작(이미 추적 중이면 유지)
            if is_collect_mode(obj):
                self._collect_start(mac, obj, "retain 수신", keep_existing=True)
            else:
                self._collect_cancel(mac, "수집이 아닌 설정으로 변경")
            return

        # 2) 측정 데이터 분류 (초음파 먼저 확인, 진동은 samplerate+numofsample 필수)
        raw_device = obj.get("dvicMacAddr") or obj.get("deviceId") or ""
        device_mac = normalize_mac(raw_device)
        if not device_mac and "/" in topic:
            device_mac = normalize_mac(topic.split("/", 1)[1])

        if classify_ultrasonic(obj, topic):
            classified: tuple[str, int | None] | None = ("ULTRASONIC", None)
        else:
            classified = classify_vibration(obj)

        if classified is None:
            self.log(f"{topic} 측정 데이터 아님", mac=device_mac, level="WARN")
            return

        kind, _frame = classified
        sensor_hex = "".join(str(obj.get("sensorData") or "").split())
        device_id = device_mac or normalize_mac(topic)

        if device_id:
            with self.lock:
                if device_id not in self.devices:
                    self.devices.append(device_id)

        # 3) 진동 신규 프로토콜 점검 (오류 시 그래프·DB 제외, HEX CSV만 저장)
        if kind != "ULTRASONIC":
            axis = kind.split("-")[-1] if kind.startswith("ADXL-") else kind
            new_protocol, protocol_warnings = inspect_vibration_protocol(obj)
            if protocol_warnings:
                self.log(
                    f"[프로토콜 점검] {device_id} / {kind} / {'; '.join(protocol_warnings)} (그래프·DB 제외, HEX CSV만 저장)",
                    mac=device_id,
                    level="WARN",
                )
                with self.lock:
                    stat = self.device_stats.setdefault(device_id, {"count": 0, "last": ""})
                    stat["count"] += 1
                    stat["last"] = short_time
                self._submit_outputs(
                    obj=obj,
                    device=device_id,
                    kind=kind,
                    axis=axis,
                    sensor_hex=sensor_hex,
                    decoded=np.asarray([], dtype=np.float64),
                    meta=None,
                    received_at=received_at,
                    valid=False,
                )
                return

            sensor_key = "ADXL" if kind.startswith("ADXL") else "PIEZO"
            default_fs = 3200.0 if sensor_key == "ADXL" else 25600.0
            fs = float(normalize_sample_rate(sensor_key, obj.get("samplerate"), default_fs))
            try:
                if kind == "PIEZO":
                    samples = decode_piezo_samples(sensor_hex, obj.get("numofsample"), new_protocol=new_protocol)
                else:
                    samples = decode_vibration_samples(sensor_hex, obj.get("numofsample"))
            except Exception as exc:
                self.log(
                    f"{kind} 디코드 오류 {device_id}/{axis} seq={obj.get('seq', '')}: {exc}",
                    mac=device_id,
                    level="ERROR",
                )
                return

            frame_record = {
                "sensorType": sensor_key,
                "axis": axis,
                "sampleRateCode": obj.get("samplerate"),
                "fs": fs,
                "sampleCount": int(len(samples)),
                "sensorDataHex": sensor_hex,
                "newProtocol": bool(new_protocol),
                "acqStatus": str(obj.get("acqStatus") or ""),
                "received_at": received_at,
            }
            with self.lock:
                self.vibe_records.setdefault(device_id, {})[axis] = frame_record
                self.latest_kind_by_mac[device_id] = "vibration"
                stat = self.device_stats.setdefault(device_id, {"count": 0, "last": ""})
                stat["count"] += 1
                stat["last"] = short_time
                self.latest_device = device_id

            self._submit_outputs(
                obj=obj,
                device=device_id,
                kind=kind,
                axis=axis,
                sensor_hex=sensor_hex,
                decoded=samples,
                meta=None,
                received_at=received_at,
                valid=True,
            )
            # 센서 데이터를 뺀 나머지 필드(gwMacAddr·Rev·batteryRmin·온도·apSsid·apRssi·seq·acqStatus 등)를 함께 보여 준다.
            fields = _packet_fields_text(obj)
            self.log(
                f"{device_id} {kind} N={len(samples)} fs={fs:g}" + (f" | {fields}" if fields else ""),
                mac=device_id,
            )
            return

        # 4) 초음파 H 프레임 디코드 + 최신 스펙트럼 캐시 + CSV/DB 저장 + MODE 1 retain 카운트
        try:
            samples, freq, meta = decode_ultrasonic_samples(sensor_hex)
        except Exception as exc:
            self.log(
                f"초음파 디코드 오류 {device_id} seq={obj.get('seq', '')}: {exc}",
                mac=device_id,
                level="ERROR",
            )
            return

        with self.lock:
            self.ultra_records[device_id] = {
                "sensor_data_hex": sensor_hex,
                "received_at": received_at,
            }
            self.latest_kind_by_mac[device_id] = "ultrasonic"
            stat = self.device_stats.setdefault(device_id, {"count": 0, "last": ""})
            stat["count"] += 1
            stat["last"] = short_time
            self.latest_device = device_id

        self._submit_outputs(
            obj=obj,
            device=device_id,
            kind="ULTRASONIC",
            axis="H",
            sensor_hex=sensor_hex,
            decoded=samples,
            meta=meta,
            received_at=received_at,
            valid=True,
        )

        peak = int(np.argmax(samples))
        fields = _packet_fields_text(obj)
        self.log(
            f"{device_id} ULTRASONIC N={len(samples)} 최대 M {float(samples[peak]):.4g} @ {float(freq[peak]):.1f} kHz"
            + (f" | {fields}" if fields else ""),
            mac=device_id,
        )
        self._collect_packet(device_id)

    def _submit_outputs(
        self,
        *,
        obj: dict[str, Any],
        device: str,
        kind: str,
        axis: str,
        sensor_hex: str,
        decoded: np.ndarray,
        meta: dict[str, Any] | None,
        received_at: str,
        valid: bool,
    ) -> None:
        """디코딩된 패킷을 `CsvWriter`에 제출하고, `valid=True`인 경우에만 `DbWriter` 단일 큐에 적재한다."""
        item = {
            "device": device,
            "kind": kind,
            "axis": axis,
            "seq": "" if obj.get("seq") is None else str(obj.get("seq")),
            "tick": "" if obj.get("tick") is None else str(obj.get("tick")),
            "battery": "" if obj.get("batteryRmin") is None else str(obj.get("batteryRmin")),
            "gw": normalize_mac(obj.get("gwMacAddr")),
            "sample_rate": obj.get("samplerate", ""),
            "num_samples": obj.get("numofsample", "") if kind != "ULTRASONIC" else 320,
            "payload_bytes": len(json.dumps(obj, ensure_ascii=False, separators=(",", ":")).encode("utf-8")),
            "acq_status": "" if obj.get("acqStatus") is None else str(obj.get("acqStatus")),
            "ap_ssid": "" if obj.get("apSsid") is None else str(obj.get("apSsid")),
            "ap_rssi": "" if obj.get("apRssi") is None else str(obj.get("apRssi")),
            "piezo_temp": "" if obj.get("piezotempr") is None else str(obj.get("piezotempr")),
            "mcu_temp": "" if obj.get("mcutempr") is None else str(obj.get("mcutempr")),
            "rev": "" if obj.get("Rev") is None else str(obj.get("Rev")),
            "protocol_valid": bool(valid),
            "sensor_data": sensor_hex,
            "decoded": np.asarray(decoded),
            "meta": meta,
            "received_at": received_at,
            "source": "",
        }
        self.csv.submit(item)
        with self.lock:
            stat = dict(self.device_stats.get(device) or {})
            messages = self.messages
        # 경량 메타만(파형 없음). graph=True면 이 MAC의 그래프 캐시가 바뀌었다는 뜻이다.
        self.live.emit(
            {
                "type": "packet",
                "mac": device,
                "sensorType": "ULTRASONIC" if kind == "ULTRASONIC" else ("ADXL" if kind.startswith("ADXL") else kind),
                "axis": axis,
                "seq": item["seq"],
                "battery": item["battery"],
                "at": received_at,
                "count": stat.get("count", 0),
                "last": stat.get("last", ""),
                "messages": messages,
                "graph": bool(valid),
            }
        )
        if valid:
            # DB 큐에는 대용량 decoded numpy 배열을 넣지 않고 원본 HEX와 메타만 넘긴다.
            db_item = {k: v for k, v in item.items() if k != "decoded"}
            self.db.submit_packet(db_item)

    # ---------------- 초음파 MODE 1 retain 2건 자동 삭제 ----------------
    def _collect_save_locked(self) -> None:
        """`_collect_lock` 보유 상태에서 수집 retain 대기 맵 스냅샷을 비동기 `app_setting`으로 저장한다."""
        # MQTT 콜백 스레드에서 호출되므로 DB 응답을 기다리지 않는다(비동기·최신 값 병합 저장).
        # 동기 저장은 초음파 패킷마다 수신 스레드를 최대 수 초씩 묶고, DB 장애 중에는 수신 전체를 지연시킨다.
        snapshot = {k: dict(v) for k, v in self._collect.items()}
        self.db.submit_setting(COLLECT_PENDING_KEY, snapshot)

    def _collect_start(self, mac: str, payload: dict[str, Any], source: str, keep_existing: bool = False) -> None:
        """초음파 `MODE 1` retain이 설정된 MAC에 대해 2패킷 수신 감시를 등록하고 DB에 비동기 저장한다."""
        mac = normalize_mac(mac)
        with self._collect_lock:
            if keep_existing and mac in self._collect:
                return
            self._collect[mac] = {
                "since": now_kst().isoformat(timespec="seconds"),
                "packets": 0,
                "source": str(source),
                "payload": dict(payload),
            }
            self._collect_save_locked()
        self.log(
            f"S/{mac} 수집 retain: 센서 데이터 {COLLECT_CONFIRM_PACKETS}건 수신 시 자동 삭제({source})",
            mac=mac,
        )

    def _collect_cancel(self, mac: str, reason: str) -> None:
        """다른 설정으로 변경되었거나 retain이 삭제된 MAC을 수집 retain 자동 삭제 감시에서 해제한다."""
        mac = normalize_mac(mac)
        with self._collect_lock:
            if self._collect.pop(mac, None) is None:
                return
            self._collect_save_locked()
        self.log(f"S/{mac} 수집 retain 삭제 대기 해제: {reason}", mac=mac)

    def _collect_packet(self, mac: str) -> None:
        """초음파 패킷 수신 시 감시 중인 MAC의 카운트를 올리고 `COLLECT_CONFIRM_PACKETS`(2건) 도달 시 비동기 retain 삭제를 트리거한다."""
        mac = normalize_mac(mac)
        with self._collect_lock:
            item = self._collect.get(mac)
            if item is None or mac in self._clearing:
                return
            item["packets"] = int(item.get("packets", 0)) + 1
            self._collect_save_locked()
            if item["packets"] < COLLECT_CONFIRM_PACKETS:
                return
            since = str(item.get("since", ""))
            self._clearing.add(mac)
        # Paho on_message 콜백 스레드 내부에서 wait_for_publish()를 호출하면 교착되므로 별도 스레드에서 삭제 발행
        threading.Thread(
            target=self._collect_clear_async,
            args=(mac, since),
            name=f"collect-clear-{mac}",
            daemon=True,
        ).start()

    def _collect_clear_async(self, mac: str, since: str) -> None:
        """별도 스레드에서 `expected_since` 일치 여부를 검증하며 초음파 `MODE 1` retain을 자동 삭제한다."""
        try:
            self.clear_retain_many(
                [mac],
                label=f"수집 retain 자동 삭제(센서 데이터 {COLLECT_CONFIRM_PACKETS}건 확인)",
                expected_since={mac: since},
            )
        except Exception as exc:
            self.log(f"S/{mac} 수집 retain 자동 삭제 실패: {exc}", mac=mac, level="WARN")
        finally:
            with self._collect_lock:
                self._clearing.discard(mac)

    def collect_pending(self) -> dict[str, dict[str, Any]]:
        """현재 자동 삭제 대기 중인 초음파 `MODE 1` MAC 목록과 수신 진행 현황(`packets`/`need`)을 반환한다."""
        with self._collect_lock:
            return {
                mac: {
                    "since": item.get("since", ""),
                    "packets": int(item.get("packets", 0)),
                    "need": COLLECT_CONFIRM_PACKETS,
                    "source": item.get("source", ""),
                }
                for mac, item in self._collect.items()
            }

    # ---------------- 다중 MAC 병렬 명령 전송 (최대 100대, 15초 마감) ----------------
    def _require_client(self) -> mqtt.Client:
        """연결된 활성 MQTT 클라이언트를 반환한다. 미연결 시 `ValueError`를 발생시킨다."""
        client = self.client
        if client is None or not self.connected:
            raise ValueError("먼저 MQTT에 연결하세요")
        return client

    def clear_retain_many(
        self,
        macs: list[str],
        label: str = "retain 삭제(수동)",
        expected_since: dict[str, str] | None = None,
    ) -> list[dict[str, Any]]:
        """대상 MAC들의 `S/<MAC>` 브로커 retain을 빈 메시지(`b""`, `retain=True`, `QoS=1`) 병렬 발행으로 삭제한다.

        `expected_since`가 주어지면 대기 중인 수집 retain의 시작 시각(`since`)이 여전히 일치하는 MAC만
        삭제해, 자동 삭제 스레드 실행 직전 사용자가 새 명령을 덮어쓴 경우의 오삭제를 방지한다.

        Args:
            macs: 삭제 대상 MAC 목록(최대 100대).
            label: 로그 및 `sensor_config` 이력에 남길 작업 라벨.
            expected_since: 자동 삭제 시 MAC별 기대 `since` 타임스탬프 맵(수동 삭제 시 None).

        Returns:
            MAC별 `[{"mac", "ok", "error"}]` PUBACK 결과 목록.
        """
        client = self._require_client()
        norm_macs = normalize_command_macs(macs)

        # 빈 메시지 송신 전 마지막 설정 스냅샷 확보
        target_macs: list[str] = []
        last_payloads: dict[str, dict[str, Any]] = {}
        for mac in norm_macs:
            with self._collect_lock:
                pending = self._collect.get(mac)
                if expected_since is not None:
                    exp = expected_since.get(mac)
                    if pending is None or pending.get("since") != exp:
                        continue
                payload = dict((pending or {}).get("payload") or {})
            with self.lock:
                payload = payload or dict(self.configs.get(mac) or {})
            target_macs.append(mac)
            last_payloads[mac] = payload

        if not target_macs:
            return []

        deadline = time.monotonic() + self.settings.puback_deadline_s
        results = publish_parallel_puback(
            client,
            target_macs,
            b"",
            qos=COMMAND_QOS,
            retain=True,
            wait_puback=True,
            deadline_monotonic=deadline,
        )

        for res in results:
            mac = res["mac"]
            if res["ok"]:
                with self._collect_lock:
                    self._collect.pop(mac, None)
                    self._collect_save_locked()
                with self.lock:
                    self.configs.pop(mac, None)
                    self.config_times.pop(mac, None)
                    self._set_retain_locked(mac, "deleted", label)
                if last_payloads.get(mac):
                    self.db.submit_sensor_config(mac, last_payloads[mac], f"{label} · 브로커 retain 없음")
                self.log(f"{label} S/{mac} QoS={COMMAND_QOS} retain=True PUBACK 확인", mac=mac)
            else:
                self.log(f"{label} S/{mac} 실패: {res['error']}", mac=mac, level="ERROR")
        return results

    def publish_command_many(
        self,
        macs: list[str],
        payload: dict[str, Any],
        *,
        label: str,
        retain: bool = True,
    ) -> tuple[str, list[dict[str, Any]]]:
        """동일 JSON 명령 페이로드를 다중 MAC(최대 100대)의 `S/<MAC>` 토픽으로 병렬 발행하고 결과를 반영한다.

        `retain=True`인 성공 MAC에 대해서는 `sensor_config` DB 기록, 메모리 retain 상태 갱신,
        초음파 `MODE 1` 자동 삭제 감시 등록/해제를 함께 처리한다.

        Args:
            macs: 대상 MAC 목록.
            payload: 전송할 명령 JSON dict.
            label: 로그·DB 이력 라벨.
            retain: 브로커 retain 설정 및 PUBACK 대기 여부(`CONFIG=?` 조회만 False).

        Returns:
            `(직렬화된_명령_JSON, MAC별_결과_리스트)` 튜플.
        """
        client = self._require_client()
        norm_macs = normalize_command_macs(macs)
        text = command_text(payload)
        qos = COMMAND_QOS if retain else self.qos
        deadline = time.monotonic() + self.settings.puback_deadline_s

        results = publish_parallel_puback(
            client,
            norm_macs,
            text.encode("utf-8"),
            qos=qos,
            retain=retain,
            wait_puback=retain,
            deadline_monotonic=deadline,
        )

        now_short = now_kst().strftime("%m-%d %H:%M:%S")
        for res in results:
            mac = res["mac"]
            if res["ok"]:
                ack = " PUBACK 확인" if retain else ""
                self.log(f"{label} S/{mac} QoS={qos} retain={retain}{ack} {text}", mac=mac)
                if retain:
                    self.db.submit_sensor_config(mac, payload, label)
                    with self.lock:
                        self.configs[mac] = dict(payload)
                        self.config_times[mac] = now_short
                        self._set_retain_locked(mac, "present", f"{label} 전송")
                    if is_collect_mode(payload):
                        self._collect_start(mac, payload, label)
                    else:
                        self._collect_cancel(mac, f"{label} 전송")
            else:
                self.log(f"{label} S/{mac} 전송 실패: {res['error']}", mac=mac, level="ERROR")
        return text, results

    def stop_to_normal_many(
        self,
        macs: list[str],
        normal_payload: dict[str, Any],
        label: str = "STOP",
    ) -> tuple[str, list[dict[str, Any]]]:
        """진동 STOP 3단계(STOP retain -> retain 삭제 -> normal retain) 병렬 실행 (단일 15초 마감)."""
        client = self._require_client()
        norm_macs = normalize_command_macs(macs)
        stop_text = command_text({"COMMPATH": "0", "SENSORTYPE": "0"})
        normal_text = command_text(normal_payload)
        deadline = time.monotonic() + self.settings.puback_deadline_s

        steps = (
            ("STOP retained", stop_text.encode("utf-8")),
            ("retained 삭제", b""),
            ("normal retained", normal_text.encode("utf-8")),
        )

        final_results: dict[str, dict[str, Any]] = {m: {"mac": m, "ok": True, "error": ""} for m in norm_macs}
        active_macs = list(norm_macs)

        for step_name, body in steps:
            if not active_macs:
                break
            # 이전 단계에서 PUBACK에 성공한 MAC들만 다음 단계로 진행
            step_results = publish_parallel_puback(
                client,
                active_macs,
                body,
                qos=COMMAND_QOS,
                retain=True,
                wait_puback=True,
                deadline_monotonic=deadline,
            )
            next_active: list[str] = []
            for res in step_results:
                mac = res["mac"]
                if res["ok"]:
                    next_active.append(mac)
                    self.log(f"{label} S/{mac} {step_name} PUBACK 확인", mac=mac)
                else:
                    final_results[mac] = {"mac": mac, "ok": False, "error": f"{step_name}: {res['error']}"}
                    self.log(f"{label} S/{mac} {step_name} 실패: {res['error']}", mac=mac, level="ERROR")
            active_macs = next_active

        # 3단계 모두 성공한 MAC만 최종 normal 설정을 DB와 메모리 retain 캐시에 반영
        now_short = now_kst().strftime("%m-%d %H:%M:%S")
        for mac in active_macs:
            self.db.submit_sensor_config(mac, normal_payload, f"{label} -> normal")
            with self.lock:
                self.configs[mac] = dict(normal_payload)
                self.config_times[mac] = now_short
                self._set_retain_locked(mac, "present", f"{label} -> normal")

        ordered = [final_results[m] for m in norm_macs]
        return f"{stop_text}\n(retain 삭제)\n{normal_text}", ordered

    def execute_command(self, body: dict[str, Any]) -> dict[str, Any]:
        """내부 API `POST /internal/ingestor/command` 요청을 해석해 적절한 명령 전송 메서드로 위임한다.

        Spring이 완성된 `payload`를 직접 넘기는 방식과 고수준 액션(`apply`, `start`, `stop`, `query`,
        `clear`, `raw`) 파라미터 방식을 모두 지원한다.

        Args:
            body: 내부 HTTP API 요청 JSON 본문.

        Returns:
            `{"ok": bool, "payload": str, "results": [{"mac", "ok", "error"}, ...]}` 응답 dict.
        """
        action = str(body.get("action") or "").strip().lower()
        macs = normalize_command_macs(body.get("macs"))
        label = str(body.get("label") or "").strip()

        # 1) Spring이 payload를 직접 구성해 전달한 경우
        if "payload" in body and body["payload"] is not None:
            payload_obj = body["payload"]
            if action == "clear":
                results = self.clear_retain_many(macs, label=label or "retain 삭제(수동)")
                return {"ok": all(r["ok"] for r in results), "payload": "", "results": results}
            if not isinstance(payload_obj, dict) or not payload_obj:
                raise ValueError("payload는 비어 있지 않은 JSON 객체여야 합니다")
            if action == "stop":
                text, results = self.stop_to_normal_many(macs, payload_obj, label=label or "STOP")
                return {"ok": all(r["ok"] for r in results), "payload": text, "results": results}
            retain = bool(body.get("retain", action != "query"))
            text, results = self.publish_command_many(
                macs,
                payload_obj,
                label=label or action or "명령 전송",
                retain=retain,
            )
            return {"ok": all(r["ok"] for r in results), "payload": text, "results": results}

        # 2) 고수준 액션/파라미터 방식
        if action == "clear":
            results = self.clear_retain_many(macs, label=label or "retain 삭제(수동)")
            return {"ok": all(r["ok"] for r in results), "payload": "", "results": results}

        if action == "query":
            text, results = self.publish_command_many(macs, {"CONFIG": "?"}, label=label or "현재 설정 조회", retain=False)
            return {"ok": all(r["ok"] for r in results), "payload": text, "results": results}

        if action == "raw":
            raw_val = body.get("raw")
            raw_payload = raw_val if isinstance(raw_val, dict) else json.loads(str(raw_val or ""))
            if not isinstance(raw_payload, dict) or not raw_payload:
                raise ValueError("raw는 비어 있지 않은 JSON 객체여야 합니다")
            text, results = self.publish_command_many(macs, raw_payload, label=label or "JSON 직접 전송", retain=True)
            return {"ok": all(r["ok"] for r in results), "payload": text, "results": results}

        sensor = str(body.get("sensorType") or body.get("sensor") or "ADXL").strip().upper()
        if sensor == "ULTRASONIC":
            if action != "apply":
                raise ValueError("초음파는 apply(MODE 명령), query, clear 액션만 지원합니다")
            cfg = ultrasonic_config(body.get("ultra_mode"), body.get("ultra_commpath", "0"), body.get("ultra_period", "600"))
            text, results = self.publish_command_many(macs, cfg, label=label or f"초음파 MODE {cfg['MODE']}", retain=True)
            return {"ok": all(r["ok"] for r in results), "payload": text, "results": results}

        period = body.get("period")
        if period is None:
            period = 1
        labels = ADXL_PROFILE_LABELS if sensor == "ADXL" else PIEZO_PROFILE_LABELS
        profile: str | tuple[str, str] = body.get("profile") or labels[-1]
        if body.get("custom"):
            profile = custom_profile(sensor, body.get("custom_rate"), body.get("custom_count"))
        g_range = body.get("g_range") or "16"
        piezo_gain = body.get("piezo_gain") if body.get("piezo_gain") is not None else "30"

        if action == "stop":
            normal = build_vibration_config(
                sensor,
                period,
                profile,
                sensor_type="1" if sensor == "PIEZO" else "2",
                g_range=g_range,
                piezo_gain=piezo_gain,
            )
            text, results = self.stop_to_normal_many(macs, normal, label=label or "STOP")
            return {"ok": all(r["ok"] for r in results), "payload": text, "results": results}

        if action in ("start", "apply"):
            code = checked_sensor_type(sensor, body.get("sensor_type"))
            cfg = build_vibration_config(
                sensor,
                period,
                profile,
                sensor_type=code,
                g_range=g_range,
                piezo_gain=piezo_gain,
            )
            text, results = self.publish_command_many(
                macs,
                cfg,
                label=label or ("START" if action == "start" else "설정 적용"),
                retain=True,
            )
            return {"ok": all(r["ok"] for r in results), "payload": text, "results": results}

        raise ValueError("지원하지 않는 action입니다 (apply, start, stop, query, clear, raw)")

    # ---------------- 상태 스냅샷 (초음파 원시 HEX + 진동 최신 프레임 HEX) ----------------
    def _build_ultrasonic_view(self, record: dict[str, Any]) -> dict[str, Any]:
        """최신 초음파 원시 HEX 프레임을 반환한다(dB 환산·다운샘플링은 Spring Java DSP가 수행)."""
        return {
            "kind": "ultrasonic",
            "sensor_data_hex": record["sensor_data_hex"],
            "received_at": record["received_at"],
        }

    def _build_vibration_frame(self, axes_map: dict[str, dict[str, Any]]) -> dict[str, Any]:
        """장비별 최신 진동 축 프레임 맵(`X`/`Y`/`Z`/`PIEZO`)을 고정 축 순서로 정렬해 응답 dict로 묶는다."""
        frames = [dict(frame) for frame in axes_map.values()]
        frames.sort(key=lambda f: ({"X": 0, "Y": 1, "Z": 2, "PIEZO": 3}.get(f.get("axis", ""), 9), f.get("axis", "")))
        latest_at = max((str(f.get("received_at") or "") for f in frames), default="")
        sensor_type = frames[0]["sensorType"] if frames else "ADXL"
        return {
            "kind": "vibration",
            "sensorType": sensor_type,
            "received_at": latest_at,
            "frames": frames,
        }

    def health_ready(self) -> dict[str, Any]:
        """준비 상태. ok는 '내부 API를 받고 수신분을 잃지 않고 저장할 수 있는가'이다.

        DB 순단 중에도 스풀로 저장하고 실시간 모니터(state)를 제공해야 하므로 DB 연결은 ok 조건이 아니다
        (K8s readinessProbe가 DB 장애 때 ingestor를 Service에서 빼면 모니터가 끊긴다). DB 상태는 db_ok로 따로 알린다.
        DB 접속을 새로 시도하지 않고 쓰기 스레드가 관리하는 상태를 그대로 쓴다(프로브 타임아웃 방지).
        """
        db_stats = self.db.stats()
        db_ok = bool(db_stats["db_ok"])
        ok = bool(db_stats["writer_alive"])
        return {
            "ok": ok,
            "mqtt_connected": self.connected,
            "mqtt_active": self.client is not None,
            "db_ok": db_ok,
            "spool_pending_files": db_stats["spool_pending_files"],
            "csv_saved": self.csv.saved,
            "csv_errors": self.csv.errors,
            "queue_size": db_stats["queue_size"],
            "packets_saved": db_stats["packets_saved"],
            "packets_duplicates": db_stats["packets_duplicates"],
            "packets_spooled": db_stats["packets_spooled"],
            "spools_replayed": db_stats["spools_replayed"],
            "packets_quarantined": db_stats["packets_quarantined"],
            "last_db_error": db_stats["last_error"],
            "live_push": self.live.stats(),
        }

    def state(self, device: str = "") -> dict[str, Any]:
        """실시간 대시보드 폴링용 전체 상태 스냅샷을 구성해 반환한다.

        Args:
            device: 그래프를 조회할 특정 MAC 주소. 비었거나 캐시에 없으면 가장 최근 수신 장비를 자동 선택한다.

        Returns:
            MQTT 연결 정보, 장비·도착 통계, retain 설정, 로그, DB/스풀 상태, 최신 초음파/진동 뷰를 담은 dict.
        """
        req_device = normalize_mac(device) if device else ""
        with self.lock:
            graph_devices = list(dict.fromkeys(list(self.ultra_records.keys()) + list(self.vibe_records.keys())))
            target = req_device if req_device in graph_devices else ""
            if not target:
                target = self.latest_device if self.latest_device in graph_devices else (graph_devices[-1] if graph_devices else "")

            ultra_snap = dict(self.ultra_records[target]) if target and target in self.ultra_records else None
            vibe_snap = (
                {axis: dict(f) for axis, f in self.vibe_records[target].items()}
                if target and target in self.vibe_records
                else None
            )
            latest_kind = self.latest_kind_by_mac.get(target, "") if target else ""

            payload: dict[str, Any] = {
                "connected": self.connected,
                "active": self.client is not None,
                "mode": self.mode,
                "origin": self.origin,
                "host": self.host,
                "port": self.port,
                "topic": self.topic,
                "qos": self.qos,
                "connected_at": self.connected_at,
                "messages": self.messages,
                "devices": list(self.devices),
                "arrivals": {k: dict(v) for k, v in self.device_stats.items()},
                "graph_devices": graph_devices,
                "latest_device": self.latest_device,
                "target": target,
                "configs": {k: dict(v) for k, v in self.configs.items()},
                "config_times": dict(self.config_times),
                "retain_state": {k: dict(v) for k, v in self.retain_state.items()},
                "csv_enabled": self.csv.enabled,
                "csv_dir": str(self.csv.session_dir or ""),
                "csv_saved": self.csv.saved,
                "csv_errors": self.csv.errors,
                "profiles": {"ADXL": list(ADXL_PROFILE_LABELS), "PIEZO": list(PIEZO_PROFILE_LABELS)},
            }

        with self._log_lock:
            payload["logs"] = list(self.logs)
        payload["collect_pending"] = self.collect_pending()
        payload["names"] = self.db.display_names()

        db_stats = self.db.stats()
        payload["db_ok"] = db_stats["db_ok"]
        payload["spool_pending_files"] = db_stats["spool_pending_files"]

        # 무거운 NumPy 다운샘플링·dB 계산은 self.lock 밖에서 수행해 MQTT 수신 스레드 경합 최소화
        latest_ultra = self._build_ultrasonic_view(ultra_snap) if ultra_snap else None
        latest_vibe = self._build_vibration_frame(vibe_snap) if vibe_snap else None
        payload["latest_ultrasonic"] = latest_ultra
        payload["latest_frame"] = latest_vibe
        if latest_kind == "ultrasonic" and latest_ultra is not None:
            payload["latest"] = latest_ultra
        elif latest_kind == "vibration" and latest_vibe is not None:
            payload["latest"] = latest_vibe
        else:
            payload["latest"] = latest_ultra or latest_vibe

        return payload
