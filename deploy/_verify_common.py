"""통합 검증 스크립트(`verify_phase4.py`, `verify_phase_c.py`) 공용 헬퍼 모듈."""

from __future__ import annotations

import http.cookiejar
import json
import os
import struct
import subprocess
import time
import urllib.error
import urllib.request
import uuid
from typing import Any

import paho.mqtt.client as mqtt

SPRING_URL = os.getenv("SPRING_URL", "http://127.0.0.1:18083")
INGESTOR_URL = os.getenv("INGESTOR_URL", "http://127.0.0.1:18100")
INTERNAL_TOKEN = os.getenv("INTERNAL_TOKEN", "dev-internal-token-change-me")
MQTT_HOST = os.getenv("MQTT_HOST", "127.0.0.1")
MQTT_PORT = int(os.getenv("MQTT_PORT", "11883"))
MARIADB_CONTAINER = os.getenv("MARIADB_CONTAINER", "sensor-mariadb")
SPRING_CONTAINER = os.getenv("SPRING_CONTAINER", "sensor-spring-api")
AI_CONTAINER = os.getenv("AI_CONTAINER", os.getenv("COMPUTE_CONTAINER", "sensor-ai"))
DB_NAME = os.getenv("MARIADB_DATABASE", "sensor_platform")
DB_USER = os.getenv("MARIADB_USER", "sensor_app")
DB_PASSWORD = os.getenv("MARIADB_PASSWORD", "sensor_app_pw_change_me")
ADMIN_USER = os.getenv("INIT_ADMIN_USERNAME", "admin")
ADMIN_PW = os.getenv("INIT_ADMIN_PASSWORD", "admin1234!")


def step(title: str) -> None:
    print(f"\n=== {title} ===", flush=True)


def ok(msg: str) -> None:
    print(f"  OK: {msg}", flush=True)


def db_query(sql: str) -> str:
    cmd = [
        "docker", "exec", MARIADB_CONTAINER,
        "mariadb", f"-u{DB_USER}", f"-p{DB_PASSWORD}", DB_NAME,
        "--batch", "--skip-column-names", "-e", sql,
    ]
    return subprocess.run(cmd, capture_output=True, text=True, check=True).stdout.strip()


def docker(*args: str) -> None:
    subprocess.run(["docker", *args], check=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE)


def wait_until(desc: str, predicate, timeout_s: float = 90.0, interval_s: float = 0.5) -> Any:
    deadline = time.monotonic() + timeout_s
    last_err: Exception | None = None
    while time.monotonic() < deadline:
        try:
            val = predicate()
            if val:
                return val
        except Exception as exc:  # noqa: BLE001
            last_err = exc
        time.sleep(interval_s)
    raise AssertionError(f"시간 초과({timeout_s}s): {desc} (last_err={last_err})")


class Client:
    """세션 쿠키(JSESSIONID) + CSRF(XSRF-TOKEN 쿠키 → X-XSRF-TOKEN 헤더)를 다루는 브라우저 대용."""

    def __init__(self, name: str) -> None:
        self.name = name
        self.jar = http.cookiejar.CookieJar()
        self.opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(self.jar))

    def cookie(self, name: str) -> str | None:
        for c in self.jar:
            if c.name == name:
                return c.value
        return None

    def raw(self, method: str, path: str, data: bytes | None, headers: dict[str, str], csrf: bool = True):
        h = dict(headers)
        if csrf and method not in ("GET", "HEAD"):
            tok = self.cookie("XSRF-TOKEN")
            if tok:
                h["X-XSRF-TOKEN"] = tok
        req = urllib.request.Request(f"{SPRING_URL}{path}", data=data, headers=h, method=method)
        try:
            with self.opener.open(req, timeout=90) as resp:
                return resp.status, resp.headers, resp.read()
        except urllib.error.HTTPError as exc:
            return exc.code, exc.headers, exc.read()

    def call(self, method: str, path: str, body: Any = None, csrf: bool = True) -> tuple[int, Any]:
        data = json.dumps(body).encode("utf-8") if body is not None else None
        headers = {"Content-Type": "application/json"} if body is not None else {}
        code, _h, raw = self.raw(method, path, data, headers, csrf)
        try:
            return code, json.loads(raw.decode("utf-8")) if raw else None
        except Exception:  # noqa: BLE001
            return code, raw

    def login(self, username: str, password: str) -> tuple[int, Any]:
        self.call("GET", "/api/auth/csrf")
        return self.call("POST", "/api/auth/login", {"username": username, "password": password})


def expect(res: tuple[int, Any], status: int, code: str | None = None, what: str = "") -> Any:
    st, body = res
    assert st == status, f"{what}: HTTP {status} 예상, 실제 {st} {str(body)[:400]}"
    if code is not None:
        assert isinstance(body, dict) and body.get("code") == code, f"{what}: code={code} 예상, 실제 {body}"
    if status >= 400:
        assert isinstance(body, dict) and {"type", "title", "status", "detail", "code"} <= set(body), (
            f"{what}: ProblemDetail 아님 {body}"
        )
    return body


def make_ultra_hex(base: float, peak_val: float) -> str:
    header = bytearray(12)
    header[8] = 25
    header[9] = 200
    arr = [base + (i % 7) * 0.01 for i in range(320)]
    arr[100] = peak_val
    return (bytes(header) + struct.pack("<320f", *arr)).hex().upper()


def publish(packets: list[tuple[str, dict[str, Any]]]) -> None:
    pub = mqtt.Client(
        callback_api_version=mqtt.CallbackAPIVersion.VERSION2,
        client_id=f"verify-{uuid.uuid4().hex[:8]}",
    )
    pub.connect(MQTT_HOST, MQTT_PORT, keepalive=30)
    pub.loop_start()
    try:
        for topic, obj in packets:
            pub.publish(topic, json.dumps(obj), qos=1).wait_for_publish(timeout=5)
    finally:
        pub.loop_stop()
        pub.disconnect()


def ultra_packets(mac: str, count: int, tick_base: int) -> list[tuple[str, dict[str, Any]]]:
    return [
        (
            f"D/{mac}",
            {
                "dvicMacAddr": mac,
                "gwMacAddr": "GW03",
                "seq": f"{i:02X}",
                "tick": str(tick_base + i),
                "sensorData": make_ultra_hex(0.4 + i * 0.02, 1.8 + i * 0.1),
            },
        )
        for i in range(count)
    ]


def packet_count(mac: str) -> int:
    return int(db_query(f"SELECT COUNT(*) FROM packet WHERE mac='{mac}'"))
