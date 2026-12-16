"""Phase 3 (spring-api) 통합 검증 스크립트.

실제 Docker 스택(mariadb + spring-api + ingestor + compute-ai + mosquitto)에 외부 REST API로 요청해
아키텍처 7장 Phase 3 완료 기준을 확인한다.

  1. 헬스·ProblemDetail(RFC 7807 + code) 오류 형식
  2. 로그인·CSRF·5회 실패 잠금·잠금 만료 후 카운터 초기화·잠금 해제
  3. 계층형 그룹 MAC 권한 필터 + IDOR 차단(장치·패킷·모니터 state·다중 MAC 명령 전체 거절)
  4. 역할(ADMIN/OPERATOR/VIEWER) 접근 제어, 마지막 ADMIN 보호
  5. 분석(packetIds 위임)·보정 설정 저장(compute-ai 검증)·ingestor 리로드
  6. 진단모델: 학습(202) → 동시 학습 409 → 학습 중 삭제 409 → 완료 → 수동 추론 → 이력 보존 삭제 → 취소
  7. 통계 대시보드 권한 필터·ΔdB 기준 기간·통계 기준 버전 저장
  8. 평면도 자동 필터·이미지 권한
  9. 감사 로그(다중 MAC target_mac='' + detail.macs[])
 10. 권한 변경 시 기존 세션 즉시 종료
 11. 장애 격리: compute-ai 중지 중 통계·목록 정상/계산만 503, spring-api 재기동 중 수집 지속 + JDBC 세션 유지

실행 전제: deploy/docker-compose.yml 전체 스택 기동 (docker compose up -d --build)
  python deploy/verify_phase3.py
"""

from __future__ import annotations

import base64
import http.cookiejar
import io
import json
import os
import struct
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
import zipfile
import zlib
from typing import Any

import paho.mqtt.client as mqtt

SPRING_URL = os.getenv("SPRING_URL", "http://127.0.0.1:18083")
INGESTOR_URL = os.getenv("INGESTOR_URL", "http://127.0.0.1:18100")
INTERNAL_TOKEN = os.getenv("INTERNAL_TOKEN", "dev-internal-token-change-me")
MQTT_HOST = os.getenv("MQTT_HOST", "127.0.0.1")
MQTT_PORT = int(os.getenv("MQTT_PORT", "11883"))
MARIADB_CONTAINER = os.getenv("MARIADB_CONTAINER", "sensor-mariadb")
SPRING_CONTAINER = os.getenv("SPRING_CONTAINER", "sensor-spring-api")
COMPUTE_CONTAINER = os.getenv("COMPUTE_CONTAINER", "sensor-compute-ai")
DB_NAME = os.getenv("MARIADB_DATABASE", "sensor_platform")
DB_USER = os.getenv("MARIADB_USER", "sensor_app")
DB_PASSWORD = os.getenv("MARIADB_PASSWORD", "sensor_app_pw_change_me")
ADMIN_USER = os.getenv("INIT_ADMIN_USERNAME", "admin")
ADMIN_PW = os.getenv("INIT_ADMIN_PASSWORD", "admin1234!")

U1, U2, A1 = "TESTP3ULTRA01", "TESTP3ULTRA02", "TESTP3ADXL01"
OP_USER, VIEW_USER, PW = "p3_operator", "p3_viewer", "p3-pass-1234"
RUN = uuid.uuid4().hex[:6]


# ---------------------------------------------------------------- helpers
def step(title: str) -> None:
    print(f"\n=== {title} ===", flush=True)


def ok(msg: str) -> None:
    print(f"  OK: {msg}", flush=True)


def db_query(sql: str) -> str:
    cmd = ["docker", "exec", MARIADB_CONTAINER, "mariadb", f"-u{DB_USER}", f"-p{DB_PASSWORD}", DB_NAME,
           "--batch", "--skip-column-names", "-e", sql]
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

    def upload(self, method: str, path: str, fields: dict[str, str], filename: str, content: bytes) -> tuple[int, Any]:
        boundary = "----p3" + uuid.uuid4().hex
        parts = []
        for k, v in fields.items():
            parts.append(f'--{boundary}\r\nContent-Disposition: form-data; name="{k}"\r\n\r\n{v}\r\n'.encode())
        parts.append(
            f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="{filename}"\r\n'
            f"Content-Type: application/octet-stream\r\n\r\n".encode() + content + b"\r\n"
        )
        parts.append(f"--{boundary}--\r\n".encode())
        code, _h, raw = self.raw(method, path, b"".join(parts), {"Content-Type": f"multipart/form-data; boundary={boundary}"})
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
        # RFC 7807 ProblemDetail 필드
        assert isinstance(body, dict) and {"type", "title", "status", "detail", "code"} <= set(body), f"{what}: ProblemDetail 아님 {body}"
    return body


def make_ultra_hex(base: float, peak_val: float) -> str:
    header = bytearray(12)
    header[8] = 25
    header[9] = 200
    arr = [base + (i % 7) * 0.01 for i in range(320)]
    arr[100] = peak_val
    return (bytes(header) + struct.pack("<320f", *arr)).hex().upper()


def make_sine_hex(n: int = 512, amp: float = 900.0) -> str:
    import math
    vals = [int(round(amp * math.sin(2 * math.pi * 100.0 * i / 3200.0))) for i in range(n)]
    return struct.pack(f">{n}h", *vals).hex().upper()


def tiny_png() -> bytes:
    def chunk(t: bytes, d: bytes) -> bytes:
        return struct.pack(">I", len(d)) + t + d + struct.pack(">I", zlib.crc32(t + d) & 0xFFFFFFFF)
    ihdr = struct.pack(">IIBBBBB", 1, 1, 8, 2, 0, 0, 0)
    idat = zlib.compress(b"\x00\xff\x00\x00")
    return b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", ihdr) + chunk(b"IDAT", idat) + chunk(b"IEND", b"")


def publish(packets: list[tuple[str, dict[str, Any]]]) -> None:
    pub = mqtt.Client(callback_api_version=mqtt.CallbackAPIVersion.VERSION2, client_id=f"verify-p3-{uuid.uuid4().hex[:8]}")
    pub.connect(MQTT_HOST, MQTT_PORT, keepalive=30)
    pub.loop_start()
    try:
        for topic, obj in packets:
            pub.publish(topic, json.dumps(obj), qos=1).wait_for_publish(timeout=5)
    finally:
        pub.loop_stop()
        pub.disconnect()


def ultra_packets(mac: str, count: int, tick_base: int) -> list[tuple[str, dict[str, Any]]]:
    return [(f"D/{mac}", {
        "dvicMacAddr": mac, "gwMacAddr": "GW03", "seq": f"{i:02X}", "tick": str(tick_base + i),
        "sensorData": make_ultra_hex(0.4 + i * 0.02, 1.8 + i * 0.1),
    }) for i in range(count)]


def packet_count(mac: str) -> int:
    return int(db_query(f"SELECT COUNT(*) FROM packet WHERE mac='{mac}'"))


# ---------------------------------------------------------------- main
def main() -> int:
    admin = Client("admin")
    op = Client("operator")
    viewer = Client("viewer")
    anon = Client("anon")

    step("0. 준비: spring-api 준비 대기 · 테스트 데이터 정리 · 센서 데이터 발행")
    wait_until("spring-api ready", lambda: anon.call("GET", "/api/health/ready")[0] == 200, timeout_s=120)
    for sql in (
        "DELETE FROM ai_infer WHERE mac LIKE 'TESTP3%'",
        "DELETE FROM device WHERE active_model_id IN (SELECT id FROM ai_model WHERE mac LIKE 'TESTP3%')",
        "DELETE FROM ai_model WHERE mac LIKE 'TESTP3%'",
        "DELETE FROM ultra_stat WHERE mac LIKE 'TESTP3%'",
        "DELETE FROM measurement WHERE mac LIKE 'TESTP3%'",
        "DELETE FROM packet WHERE mac LIKE 'TESTP3%'",
        "DELETE FROM sensor_placement WHERE mac LIKE 'TESTP3%'",
        "DELETE FROM site_state_history WHERE mac LIKE 'TESTP3%'",
        "DELETE FROM device WHERE mac LIKE 'TESTP3%'",
        "DELETE FROM floor_plan WHERE name LIKE 'P3-%'",
        "DELETE FROM sensor_group WHERE name LIKE 'P3-%'",
        f"DELETE FROM app_user WHERE username IN ('{OP_USER}', '{VIEW_USER}')",
        "UPDATE app_user SET failed_login_count = 0, locked_until = NULL, enabled = TRUE, role = 'ADMIN' "
        f"WHERE username = '{ADMIN_USER}'",
    ):
        db_query(sql)
    # ingestor가 테스트 브로커에 연결돼 있도록 보장
    req = urllib.request.Request(
        f"{INGESTOR_URL}/internal/ingestor/connect",
        data=json.dumps({"host": "mosquitto", "port": 1883, "topic": "V/#,D/#", "qos": 1, "csv_enabled": False}).encode(),
        headers={"Content-Type": "application/json", "X-Internal-Token": INTERNAL_TOKEN}, method="POST")
    urllib.request.urlopen(req, timeout=15).read()
    time.sleep(1.0)
    vhex = make_sine_hex()
    adxl_pub = [
        (f"V/{A1}", {"dvicMacAddr": A1, "gwMacAddr": "GW03", "seq": s, "tick": str(93001 + idx), "samplerate": "0x0F",
                     "numofsample": 512, "acqStatus": "OK", "sensorData": vhex})
        for idx in range(3)
        for s in ("1A", "2B", "3C")
    ]
    publish(ultra_packets(U1, 8, 91000) + ultra_packets(U2, 3, 92000) + adxl_pub)
    wait_until("테스트 패킷 20건 적재", lambda: int(db_query("SELECT COUNT(*) FROM packet WHERE mac LIKE 'TESTP3%'")) == 20)
    db_query(f"UPDATE device SET display_name = CONCAT('P3 ', mac), visible = TRUE WHERE mac IN ('{U1}','{U2}','{A1}')")
    u1_ids = [int(x) for x in db_query(f"SELECT id FROM packet WHERE mac='{U1}' ORDER BY id").splitlines()]
    u2_ids = [int(x) for x in db_query(f"SELECT id FROM packet WHERE mac='{U2}' ORDER BY id").splitlines()]
    ok(f"패킷 적재: {U1} {len(u1_ids)}건, {U2} {len(u2_ids)}건, {A1} 9건(3세트)")

    step("1. 헬스 · ProblemDetail 오류 형식")
    assert anon.call("GET", "/api/health/live") == (200, {"ok": True})
    st, body = anon.call("GET", "/api/health/ready")
    assert st == 200 and body["db_ok"] is True
    expect(anon.call("GET", "/api/auth/me"), 401, "UNAUTHORIZED", "미로그인 /me")
    ok("live/ready 200, 미로그인 401 ProblemDetail(code=UNAUTHORIZED)")

    step("2. 로그인 · CSRF · 잠금")
    me = expect(admin.login(ADMIN_USER, ADMIN_PW), 200, what="admin 로그인")
    assert me["role"] == "ADMIN" and me["allMacs"] is True
    expect(admin.call("POST", "/api/auth/logout", {}, csrf=False), 403, "CSRF_INVALID", "CSRF 헤더 없음")
    expect(admin.call("GET", "/api/does-not-exist"), 404, "NOT_FOUND", "없는 경로")
    ok("ADMIN 로그인, CSRF 헤더 없는 POST 403(CSRF_INVALID), 없는 경로 404")

    # 그룹: P3-SITE ⊃ P3-LINE (계층), P3-OTHER (별도)
    site = expect(admin.call("POST", "/api/admin/groups", {"name": f"P3-SITE-{RUN}", "description": "site"}), 200)
    line = expect(admin.call("POST", "/api/admin/groups", {"name": f"P3-LINE-{RUN}", "parentId": site["id"]}), 200)
    other = expect(admin.call("POST", "/api/admin/groups", {"name": f"P3-OTHER-{RUN}"}), 200)
    expect(admin.call("PUT", f"/api/admin/groups/{site['id']}/devices", {"macs": [A1]}), 200)
    expect(admin.call("PUT", f"/api/admin/groups/{line['id']}/devices", {"macs": [U1.lower()]}), 200)
    expect(admin.call("PUT", f"/api/admin/groups/{other['id']}/devices", {"macs": [U2]}), 200)
    expect(admin.call("PUT", f"/api/admin/groups/{other['id']}/devices", {"macs": ["bad mac!"]}), 400, "BAD_REQUEST", "잘못된 MAC")
    expect(admin.call("PATCH", f"/api/admin/groups/{site['id']}", {"parentId": line["id"]}), 400, what="순환 계층")
    op_u = expect(admin.call("POST", "/api/admin/users", {"username": OP_USER, "password": PW, "displayName": "운영자",
                                                         "role": "OPERATOR", "groupIds": [site["id"]]}), 200)
    view_u = expect(admin.call("POST", "/api/admin/users", {"username": VIEW_USER, "password": PW, "displayName": "뷰어",
                                                           "role": "VIEWER", "groupIds": [site["id"]]}), 200)
    expect(admin.call("POST", "/api/admin/users", {"username": OP_USER, "password": PW, "role": "VIEWER"}), 409, what="중복 아이디")
    expect(admin.call("POST", "/api/admin/users", {"username": "p3x", "password": "short", "role": "VIEWER"}), 400, what="짧은 비번")
    ok("계층 그룹 3개, 사용자 2명 생성(중복 409, 약한 비밀번호 400, 순환 계층 400)")

    admin_id = int(db_query(f"SELECT id FROM app_user WHERE username='{ADMIN_USER}'"))
    if int(db_query("SELECT COUNT(*) FROM app_user WHERE role='ADMIN' AND enabled=TRUE")) == 1:
        expect(admin.call("PATCH", f"/api/admin/users/{admin_id}", {"role": "OPERATOR"}), 409, "LAST_ADMIN", "마지막 ADMIN 강등")
        ok("마지막 활성 ADMIN 강등 409(LAST_ADMIN)")

    bad = Client("bad")
    for i in range(4):
        expect(bad.login(VIEW_USER, "wrong-password"), 401, "INVALID_CREDENTIALS", f"실패 {i + 1}")
    expect(bad.login(VIEW_USER, "wrong-password"), 401, "ACCOUNT_LOCKED", "5회째 잠금")
    expect(bad.login(VIEW_USER, PW), 401, "ACCOUNT_LOCKED", "잠금 중 올바른 비번")
    ok("5회 연속 실패 → 잠금, 잠금 중에는 올바른 비밀번호도 거절")
    # 잠금 만료 시뮬레이션: 만료 직후 1회 실패로 다시 잠기면 안 된다
    db_query(f"UPDATE app_user SET locked_until = DATE_SUB(NOW(3), INTERVAL 1 MINUTE) WHERE username='{VIEW_USER}'")
    expect(bad.login(VIEW_USER, "wrong-password"), 401, "INVALID_CREDENTIALS", "잠금 만료 후 첫 실패")
    assert db_query(f"SELECT failed_login_count FROM app_user WHERE username='{VIEW_USER}'") == "1"
    ok("잠금 만료 후 실패 카운터 1부터 다시 셈(즉시 재잠금 없음)")
    expect(admin.call("PATCH", f"/api/admin/users/{view_u['id']}", {"unlock": True}), 200)
    expect(viewer.login(VIEW_USER, PW), 200, what="viewer 로그인")
    expect(op.login(OP_USER, PW), 200, what="operator 로그인")
    ok("관리자 잠금 해제 후 로그인")

    step("3. 그룹 MAC 권한 필터 · IDOR 차단 (OPERATOR)")
    devs = expect(op.call("GET", "/api/devices"), 200)
    macs = sorted(d["mac"] for d in devs["items"])
    assert macs == sorted([A1, U1]), f"OPERATOR 장치 목록 {macs}"
    ok(f"장치 목록 = 할당 MAC만 {macs} (하위 그룹 P3-LINE의 {U1} 포함, {U2} 제외)")
    expect(op.call("GET", f"/api/devices/{U2}"), 403, "FORBIDDEN_MAC", "비할당 장치 상세")
    expect(op.call("GET", f"/api/devices/{U2}/photo"), 403, "FORBIDDEN_MAC", "비할당 장치 사진")
    expect(op.call("POST", "/api/analysis/ultrasonic", {"packetIds": [u1_ids[0], u2_ids[0]]}), 403, "FORBIDDEN_MAC", "패킷 IDOR")
    expect(op.call("POST", "/api/analysis/ultrasonic", {"packetIds": [999999999]}), 404, "NOT_FOUND", "없는 패킷")
    res = expect(op.call("POST", "/api/analysis/ultrasonic", {"packetIds": u1_ids[:2]}), 200, what="허용 패킷 분석")
    assert len(res["items"]) == 2 and len(res["items"][0]["magnitude"]) > 0
    ok("비할당 장치·사진 403, 허용+비허용 packetIds 혼합 403, 없는 패킷 404, 허용 패킷 분석 200")
    expect(op.call("GET", f"/api/models/packets?mac={U2}"), 403, "FORBIDDEN_MAC", "비할당 초음파 목록")

    expect(op.call("POST", "/api/monitor/command", {"action": "query", "sensorType": "ULTRASONIC", "macs": [U1, U2]}),
           403, "FORBIDDEN_MAC", "다중 MAC 중 1대 비허용")
    cmd = expect(op.call("POST", "/api/monitor/command", {"action": "query", "sensorType": "ULTRASONIC", "macs": [U1]}), 200)
    assert cmd["results"][0]["mac"] == U1, cmd
    ok("다중 MAC 명령: 1대라도 비허용이면 전체 403, 허용 MAC만이면 전송")

    state = expect(op.call("GET", "/api/monitor/state"), 200)
    dumped = json.dumps(state, ensure_ascii=False)
    assert U2 not in dumped, f"OPERATOR 모니터 state에 비할당 MAC 노출: {U2}"
    assert U1 in dumped
    expect(op.call("GET", f"/api/monitor/state?device={U2}"), 403, "FORBIDDEN_MAC", "비할당 모니터 대상")
    ok("수신 모니터 state(장치·로그·retain·최신 프레임)에 비할당 MAC 문자열 없음")

    # 모니터 실시간 그래프 옵션(GET/POST /api/monitor/view) · DB SRSS 한계 반영 · JSON 원문 전송(raw) · IFFT 검증
    expect(admin.call("PUT", f"/api/devices/{A1}/srss-limit", {"limitMmS": 6.2, "goodMmS": 1.5, "cautionMmS": 3.0}), 200)
    expect(op.call("POST", "/api/monitor/view", {"options": {"adxl": {"fft_unit": "mm/s RMS"}}}), 200)
    mv = expect(op.call("GET", "/api/monitor/view"), 200)
    assert mv["options"]["adxl"]["fft_unit"] == "mm/s RMS", mv
    st_a1 = expect(op.call("GET", f"/api/monitor/state?device={A1}"), 200)
    vc = st_a1.get("latest_vibration_computed") or {}
    assert vc.get("fft_label") == "mm/s RMS" and abs((vc.get("srss_limit") or {}).get("value", 0) - 6.2) < 1e-6, vc.get("srss_limit")
    expect(op.call("POST", "/api/monitor/view", {"options": {}}), 200)
    raw_cmd = expect(op.call("POST", "/api/monitor/command", {"action": "raw", "macs": [U1], "raw": {"MODE": 0, "SENSING_PERIOD": "600"}}), 200)
    assert raw_cmd["results"][0]["ok"] is True, raw_cmd
    ifft_res = expect(op.call("POST", "/api/monitor/fft-check", {"device": A1}), 200)
    assert ifft_res.get("ok") is True and ifft_res.get("passed") is True and ifft_res.get("axes"), ifft_res
    ok("모니터 /view 옵션 저장·DB SRSS 한계(6.2) 반영, action=raw JSON 직접 전송, /fft-check IFFT PASS")

    step("4. 역할 접근 제어")
    expect(viewer.call("GET", "/api/monitor/state"), 403, "FORBIDDEN_ROLE", "VIEWER 모니터")
    expect(viewer.call("POST", "/api/models/train", {}), 403, "FORBIDDEN_ROLE", "VIEWER 학습")
    expect(op.call("GET", "/api/admin/users"), 403, "FORBIDDEN_ROLE", "OPERATOR 사용자 관리")
    expect(op.call("GET", "/api/settings/retention"), 403, "FORBIDDEN_ROLE", "OPERATOR 보관 설정")
    expect(op.call("GET", "/api/import/csv/status"), 403, "FORBIDDEN_ROLE", "OPERATOR CSV")
    expect(op.call("PUT", "/api/analysis/ultrasonic-db", {"offset_db": 60}), 403, "FORBIDDEN_ROLE", "OPERATOR dB 보정")
    assert expect(viewer.call("GET", "/api/site/status"), 200)["counts"]["total"] >= 1
    ret = expect(admin.call("PUT", "/api/settings/retention", {"days": 365}), 200)
    assert ret["days"] == 365 and expect(admin.call("GET", "/api/settings/retention"), 200)["days"] == 365
    expect(admin.call("PUT", "/api/settings/retention", {"days": -1}), 400, what="음수 보관")
    expect(admin.call("PUT", "/api/settings/retention", {"days": 180}), 200)
    expect(admin.call("GET", "/api/import/csv/status"), 200)
    ok("VIEWER 모니터·학습 403, OPERATOR 관리·보관·CSV·보정 403, ADMIN 보관 기간 저장/검증")

    step("5. 분석 · 내부 변환(축/gN/LPF/평균/PSD/속도이력/ZIP) · 보정 설정 (compute-ai 단일 출처 검증)")
    d = expect(op.call("GET", "/api/analysis/defaults"), 200)
    assert "analysis" in d and "ultrasonicDb" in d and "statProfile" in d
    sets = expect(op.call("GET", f"/api/analysis/sets?mac={A1}&sensorType=ADXL"), 200)
    assert len(sets["sets"]) >= 3 and sets["sets"][0]["complete"] is True and len(sets["sets"][0]["packetIds"]) == 3, sets
    adxl_groups = [s["packetIds"] for s in sets["sets"][:3]]

    # 5-1. 일반 FFT: gN · SRSS · SRSS 한계선(f/y) · window_factor · formula · rotation
    vib = expect(op.call("POST", "/api/analysis/vibration", {
        "packetIds": adxl_groups[0],
        "groups": adxl_groups,
        "index": 0,
        "options": {"adxl": {"fft_unit": "mm/s RMS", "rpm": 1800, "rot_axis": "X", "rot_type": "팬 날개"}},
    }), 200)
    assert vib.get("srss", {}).get("ok") and vib.get("gn", {}).get("ok"), str(vib)[:300]
    assert vib.get("srss_limit", {}).get("ok") and len(vib["srss_limit"].get("f") or []) >= 2, vib.get("srss_limit")
    assert abs(vib["srss_limit"]["value"] - 6.2) < 1e-6, vib["srss_limit"]
    assert vib.get("window_factor") and vib.get("formula") and "rotation" in vib, vib.keys()

    # 5-2. adxl.axes 필터링(X만 켜고 gN/SRSS 끄기)
    vib_x = expect(op.call("POST", "/api/analysis/vibration", {
        "packetIds": adxl_groups[0],
        "options": {"adxl": {"axes": {"X": True, "Y": False, "Z": False, "gN": False, "SRSS": False}}},
    }), 200)
    assert set(vib_x["fft"]) == {"X"} and not vib_x["gn"]["ok"] and not vib_x["srss"]["ok"], vib_x.keys()

    # 5-3. LPF auto=False 시 20Hz LPF가 100Hz 피크를 실제 감쇠하는지 검증
    lpf_base = {"raw": False, "fft": True, "freq": 20.0, "extra": 4}
    v_bypass = expect(op.call("POST", "/api/analysis/vibration", {
        "packetIds": adxl_groups[0],
        "options": {"adxl": {"fft_unit": "g RMS", "filters": {"LPF": {**lpf_base, "auto": True}}}},
    }), 200)
    v_cut = expect(op.call("POST", "/api/analysis/vibration", {
        "packetIds": adxl_groups[0],
        "options": {"adxl": {"fft_unit": "g RMS", "filters": {"LPF": {**lpf_base, "auto": False}}}},
    }), 200)
    def peak_near_100(res_obj):
        xs = res_obj["fft"]["X"]["f"]
        ys = res_obj["fft"]["X"]["y"]
        return max(y for f, y in zip(xs, ys) if abs(f * 1000.0 - 100.0) <= 10.0)
    assert peak_near_100(v_cut) < peak_near_100(v_bypass) * 0.2, (peak_near_100(v_cut), peak_near_100(v_bypass))

    # 5-4. FFT Linear Averaging + 다중 패킷 Welch PSD(판정/단계) + 속도 RMS 이력 + ZIP 내보내기
    v_avg = expect(op.call("POST", "/api/analysis/vibration", {
        "packetIds": adxl_groups[0], "groups": adxl_groups, "index": 0,
        "options": {"fft_avg": True, "fft_avg_count": "2"},
    }), 200)
    assert v_avg.get("fft_avg", {}).get("on") is True and "2" in (v_avg.get("avg_status") or ""), v_avg.get("avg_status")

    v_psd = expect(op.call("POST", "/api/analysis/vibration", {
        "packetIds": adxl_groups[0], "groups": adxl_groups, "index": 0,
        "options": {"fft_avg": True, "fft_avg_count": "전체",
                    "psd": {"on": True, "segment": "256", "overlap": 50, "target": 30},
                    "adxl": {"fft_unit": "mm/s RMS"}},
    }), 200)
    assert v_psd["psd"]["on"] and v_psd["psd"].get("steps") and v_psd["psd"].get("judgement"), v_psd["psd"]

    hist_res = expect(op.call("POST", "/api/analysis/vibration/history", {
        "groups": adxl_groups,
        "options": {"psd": {"on": True, "segment": "256", "overlap": 50, "target": 30}},
    }), 200)
    assert len(hist_res.get("rows") or []) == 3 and hist_res["rows"][0]["srss"] > 0, hist_res

    exp_res = expect(op.call("POST", "/api/analysis/vibration/export", {
        "groups": adxl_groups,
        "options": {"psd": {"on": True, "segment": "256", "overlap": 50, "target": 30}},
    }), 200)
    zbytes = base64.b64decode(exp_res["contentBase64"])
    znames = zipfile.ZipFile(io.BytesIO(zbytes)).namelist()
    assert len([n for n in znames if n.endswith(".csv")]) == 4 and any(n.endswith(".json") for n in znames), znames

    expect(op.call("POST", "/api/analysis/vibration", {"packetIds": u1_ids[:1]}), 400, "BAD_REQUEST", "초음파 패킷을 진동 분석")
    ok("분석 전체: 축/gN/SRSS한계선/보정계수/계산식/회전후보, LPF auto=False 감쇠, FFT평균, PSD단계, 속도이력(3세트), ZIP(CSV4+JSON1)")
    expect(admin.call("PUT", "/api/analysis/ultrasonic-db", {"offset_db": 999}), 400, what="dB 보정 범위 초과")
    usdb = expect(admin.call("PUT", "/api/analysis/ultrasonic-db",
                             {"offset_db": 63.4, "corrections": [[25, 15.8], [45, 0], [80, 16.8]]}), 200)
    assert usdb["ingestorReloaded"] is True and usdb["config"]["corrections"][1] == [45.0, 0.0], usdb
    expect(admin.call("PUT", "/api/analysis/mems-correction", {"correction": {"frequency_divisor": 0}}), 400, what="MEMS 0 나눗수")
    mems = expect(admin.call("PUT", "/api/analysis/mems-correction", {"gPerLsb": 0.00390625}), 200)
    assert abs(mems["g_per_lsb"] - 0.00390625) < 1e-12
    ok("dB 보정: 잘못된 값 400 / 저장 + ingestor 리로드, MEMS: 잘못된 값 400 / 저장")

    step("6. 진단모델 학습 · 추론 · 삭제 (OPERATOR)")
    expect(op.call("POST", "/api/models/train", {"mac": U1, "name": f"p3-few-{RUN}", "packetIds": u1_ids[:4]}),
           400, "BAD_REQUEST", "학습 4건")
    expect(op.call("POST", "/api/models/train", {"mac": U2, "name": f"p3-x-{RUN}", "packetIds": u2_ids}),
           403, "FORBIDDEN_MAC", "비할당 MAC 학습")
    expect(op.call("POST", "/api/models/train", {"mac": U1, "name": f"p3-mix-{RUN}", "packetIds": u1_ids[:5] + u2_ids[:1]}),
           403, "FORBIDDEN_MAC", "타 MAC 패킷 섞어 학습")
    name = f"p3-model-{RUN}"
    tr = expect(op.call("POST", "/api/models/train", {"mac": U1, "name": name, "packetIds": u1_ids[:6], "epochs": 2}), 202)
    mid = tr["modelId"]
    fk = db_query(f"SELECT file_key FROM ai_model WHERE id={mid}")
    assert fk.startswith("m_") and len(fk) == 34, fk
    expect(admin.call("POST", "/api/models/train", {"mac": U1, "name": f"p3-second-{RUN}", "packetIds": u1_ids[:5]}),
           409, "TRAINING_IN_PROGRESS", "동시 학습")
    st, body = op.call("DELETE", f"/api/models/{mid}")
    if db_query(f"SELECT status FROM ai_model WHERE id={mid}") == "training" or st == 409:
        assert st == 409 and body.get("code") == "MODEL_TRAINING", f"학습 중 삭제 409 예상: {st} {body}"
        ok("학습 중 삭제 409(MODEL_TRAINING)")
    ok(f"학습 시작 202 (file_key={fk}), 동시 학습 409, 4건/비할당/혼합 거절")
    final = wait_until("학습 완료", lambda: (lambda r: r[1] if r[0] == 200 and r[1]["status"] != "training" else None)(
        op.call("GET", f"/api/models/train/{mid}")), timeout_s=300, interval_s=2.0)
    assert final["status"] == "ready", f"학습 결과 {final}"
    ok(f"학습 완료 ready (threshold={final['threshold']:.6g}, {final['trainSeconds']}s)")

    lst = expect(op.call("GET", f"/api/models?mac={U1}"), 200)
    assert any(m["id"] == mid for m in lst["items"]) and any(m["isDefault"] for m in lst["items"])
    assert all(m["mac"] in ("*", U1) for m in expect(op.call("GET", "/api/models"), 200)["items"])
    det = expect(op.call("GET", f"/api/models/{mid}"), 200)
    assert det["packetCount"] == 6 and isinstance(det["trainScores"], list)
    expect(op.call("PUT", f"/api/devices/{U1}/active-model", {"autoInferEnabled": True, "activeModelId": mid}), 200)
    inf = expect(op.call("POST", "/api/models/infer", {"modelId": mid, "packetId": u1_ids[7]}), 200)
    assert "score" in inf and inf["packetId"] == u1_ids[7]
    expect(op.call("POST", "/api/models/infer", {"modelId": mid, "packetId": u2_ids[0]}), 403, "FORBIDDEN_MAC", "비할당 패킷 추론")
    pk = expect(op.call("GET", f"/api/models/packets/{u1_ids[7]}"), 200)
    assert pk["history"] and pk["history"][0]["source"] == "manual" and len(pk["dbSpl"]) > 0
    page = expect(op.call("GET", f"/api/models/packets?mac={U1}&manualModel={mid}&size=5"), 200)
    assert page["total"] == len(u1_ids) and len(page["rows"]) == 5
    train_only = expect(op.call("GET", f"/api/models/packets?mac={U1}&trainOf={mid}&size=20"), 200)
    assert train_only["total"] == 6, train_only
    scored_q = expect(op.call("GET", f"/api/models/packets?mac={U1}&scoreMin=0&scoreMax=9999&size=20"), 200)
    assert "rows" in scored_q
    ids_all = expect(op.call("GET", f"/api/models/packets?mac={U1}&ids=1"), 200)
    assert len(ids_all["ids"]) == len(u1_ids)
    expect(op.call("PATCH", f"/api/models/{mid}/threshold", {"threshold": 0}), 400, what="임계치 0")
    expect(op.call("PATCH", f"/api/models/{mid}/threshold", {"threshold": 0.5}), 200)
    def_id = int(db_query("SELECT id FROM ai_model WHERE file_key='default'"))
    expect(op.call("PATCH", f"/api/models/{def_id}/threshold", {"threshold": 0.02}), 403, "FORBIDDEN_ROLE", "기본모델 임계치")
    expect(op.call("PATCH", f"/api/models/{mid}/name", {"name": f"{name}-r"}), 200)
    expect(op.call("DELETE", f"/api/models/{def_id}"), 400, what="기본 모델 삭제")
    ok("목록(공용+할당), 상세, 적용, 수동 추론(ai_infer 기록), 패킷 목록/전체 ID, 임계치·이름 권한")

    hist = expect(op.call("GET", f"/api/models/history?modelId={mid}"), 200)
    assert hist["total"] >= 1
    deleted = expect(op.call("DELETE", f"/api/models/{mid}"), 200)
    assert deleted["fileDeleted"] is True, deleted
    kept = db_query(f"SELECT COUNT(*), MAX(model_id IS NULL), MAX(model_name) FROM ai_infer WHERE mac='{U1}' AND source='manual'").split("\t")
    assert int(kept[0]) >= 1 and kept[1] == "1" and kept[2].startswith(name), kept
    assert db_query(f"SELECT active_model_id IS NULL FROM device WHERE mac='{U1}'") == "1"
    ok("모델 삭제: 파일 삭제 위임, 추론 이력 보존(model_id NULL + model_name 사본), 적용 장치는 기본 모델로")
    dh = expect(op.call("POST", "/api/models/history/delete", {"mac": U1, "all": True}), 200)
    assert dh["deleted"] >= 1 and db_query(f"SELECT COUNT(*) FROM ai_infer WHERE mac='{U1}' AND source='manual'") == "0"
    ok("수동 테스트 이력 삭제")

    tr2 = expect(op.call("POST", "/api/models/train", {"mac": U1, "name": f"p3-cancel-{RUN}", "packetIds": u1_ids[:5], "epochs": 50}), 202)
    cancel = expect(op.call("POST", f"/api/models/train/{tr2['modelId']}/cancel", {}), 200)
    assert cancel["status"] in ("canceled", "ready"), cancel
    ok(f"학습 취소 → {cancel['status']}")
    wait_until("취소 후 학습 슬롯 해제", lambda: db_query("SELECT COUNT(*) FROM ai_model WHERE status='training'") == "0", timeout_s=60)

    step("7. 통계 대시보드 · ΔdB 기준 · 통계 기준 버전")
    us = expect(op.call("GET", "/api/stats/ultrasonic?period=all"), 200)
    us_macs = [s["mac"] for s in us["sensors"]]
    assert U1 in us_macs and U2 not in us_macs, us_macs
    vs = expect(op.call("GET", "/api/stats/vibration?period=7d"), 200)
    assert all(i["mac"] in (A1, U1) for i in vs["items"]) and vs["bucket"] == "day"
    expect(op.call("GET", f"/api/stats/vibration?mac={U2}"), 403, "FORBIDDEN_MAC", "비할당 통계")
    expect(op.call("PUT", "/api/stats/ultrasonic/baseline", {"days": 3}), 403, "FORBIDDEN_ROLE", "OPERATOR 기준 일수")
    expect(op.call("PUT", "/api/stats/ultrasonic/baseline", {"mac": U2, "action": "reset"}), 403, "FORBIDDEN_MAC", "비할당 기준")
    b = expect(op.call("PUT", "/api/stats/ultrasonic/baseline", {"mac": U1, "action": "reset"}), 200)
    assert U1 in b["starts"]
    expect(admin.call("PUT", "/api/stats/ultrasonic/baseline", {"mac": U2, "action": "reset"}), 200)
    assert U2 not in expect(op.call("GET", "/api/stats/ultrasonic/baseline"), 200)["starts"]
    expect(admin.call("PUT", "/api/stats/ultrasonic/baseline", {"mac": U1, "action": "auto"}), 200)
    expect(admin.call("PUT", "/api/stats/ultrasonic/baseline", {"mac": U2, "action": "auto"}), 200)
    ok("초음파/진동 대시보드 할당 MAC만, 기준 기간 권한(일수=ADMIN, 센서별=할당 OPERATOR), 타 센서 기준 비노출")
    expect(admin.call("POST", "/api/stats/vibration/profiles",
                      {"settings": {"filters": {"hpf": {"on": True, "hz": 2000}, "lpf": {"on": True, "hz": 1000}}}}),
           400, what="HPF >= LPF")
    status_now = expect(admin.call("GET", "/api/stats/status"), 200)
    if not status_now.get("rebuilding"):
        prof = expect(admin.call("POST", "/api/stats/vibration/profiles", {
            "settings": {
                "filters": {"hpf": {"on": True, "hz": 10, "order": 4}, "lpf": {"on": True, "hz": 1000, "order": 4},
                            "notch": {"on": False, "hz": 975, "width": 20}},
                "window": {"name": "Kaiser", "beta": 8.6},
                "psd": {"segment": "전체", "overlap": 50, "target": 30},
                "g_per_lsb": 0.00390625,
                "piezo": {"vmax": 3.89, "amax": 4096, "sensitivity": 100},
            },
            "note": f"p3 {RUN}",
        }), 201)
        assert prof["active"] == prof["createdId"] and "HPF 10Hz" in prof["items"][0]["summary"]
        ok(f"통계 기준 전체 파라미터 검증(HPF>=LPF 400) · 새 버전 {prof['createdId']} 저장·활성화·재집계 시작={prof['rebuildStarted']}")
    st_rb, _ = admin.call("POST", "/api/stats/rebuild", {"target": "bogus"})
    assert st_rb == 400

    step("8. 평면도 자동 필터 · 이미지 권한")
    p1 = expect(admin.upload("POST", "/api/site/plans", {"name": f"P3-plan-A-{RUN}", "width": "800", "height": "600"}, "a.png", tiny_png()), 201)
    p2 = expect(admin.upload("POST", "/api/site/plans", {"name": f"P3-plan-B-{RUN}"}, "b.png", tiny_png()), 201)
    expect(admin.upload("POST", "/api/site/plans", {"name": "P3-bad"}, "x.png", b"not a png"), 400, what="위장 이미지")
    existing = expect(admin.call("GET", "/api/site/plans"), 200)["placements"]
    keep = [{"mac": p["mac"], "planId": p["planId"], "x": p["x"], "y": p["y"]} for p in existing if not p["mac"].startswith("TESTP3")]
    expect(admin.call("PUT", "/api/site/placements", {"placements": keep + [
        {"mac": U1, "planId": p1["id"], "x": 0.5, "y": 0.5}, {"mac": U2, "planId": p2["id"], "x": 0.2, "y": 0.2}]}), 200)
    expect(admin.call("PUT", "/api/site/placements", {"placements": keep + [{"mac": U1, "planId": 99999999, "x": 0.1, "y": 0.1}]}),
           400, "DATA_INTEGRITY", "없는 평면도")
    # 실패한 요청이 롤백됐는지 (단일 트랜잭션)
    assert db_query(f"SELECT COUNT(*) FROM sensor_placement WHERE mac IN ('{U1}','{U2}')") == "2"
    plans = expect(op.call("GET", "/api/site/plans"), 200)
    pids = [p["id"] for p in plans["plans"]]
    assert p1["id"] in pids and p2["id"] not in pids and all(pl["mac"] != U2 for pl in plans["placements"])
    st_img, hdrs, _ = op.raw("GET", f"/api/site/plans/{p1['id']}/image", None, {})
    assert st_img == 200 and hdrs.get("X-Content-Type-Options") == "nosniff"
    expect(op.call("GET", f"/api/site/plans/{p2['id']}/image"), 403, "FORBIDDEN_PLAN", "비허용 평면도 이미지")
    db_query(
        f"INSERT INTO site_state_history (mac, prev_state, state, link, alarm) VALUES "
        f"('{U1}', 'ok', 'alarm', 'ok', 'alarm'), ('{U2}', 'ok', 'alarm', 'ok', 'alarm')"
    )
    ev_u1 = expect(op.call("GET", f"/api/site/events?includeAcked=true&limit=8&mac={U1}"), 200)
    assert ev_u1.get("items") and all(i["mac"] == U1 for i in ev_u1["items"]), ev_u1
    ev_u2 = expect(op.call("GET", f"/api/site/events?includeAcked=true&limit=8&mac={U2}"), 200)
    assert ev_u2.get("items") == [], f"비허용 센서 이력 노출: {ev_u2}"
    ok("할당 MAC 평면도만 노출, 비허용 이미지 403, 개별 센서 상태 이력(mac 필터+비허용 빈 목록), 배치 단일 트랜잭션")

    step("9. 감사 로그")
    expect(admin.call("POST", "/api/monitor/command", {"action": "query", "sensorType": "ULTRASONIC", "macs": [U1, U2]}), 200)
    logs = expect(admin.call("GET", "/api/admin/audit-logs?action=SENSOR_COMMAND&size=5"), 200)
    multi = next(i for i in logs["items"] if len(i["detail"].get("macs", [])) == 2)
    assert multi["targetMac"] == "" and sorted(multi["detail"]["macs"]) == sorted([U1, U2])
    for action in ("LOGIN_LOCKED", "MODEL_TRAIN", "MODEL_DELETE", "ULTRASONIC_DB_UPDATE", "GROUP_DEVICES_REPLACE", "ANALYSIS_EXPORT"):
        assert expect(admin.call("GET", f"/api/admin/audit-logs?action={action}&size=1"), 200)["total"] >= 1, action
    ok("다중 MAC 명령 target_mac='' + detail.macs[], 잠금·학습·삭제·설정·그룹·ZIP내보내기 감사 기록")

    step("10. 권한 변경 시 기존 세션 즉시 종료")
    expect(admin.call("PATCH", f"/api/admin/users/{op_u['id']}", {"role": "VIEWER"}), 200)
    expect(op.call("GET", "/api/auth/me"), 401, "UNAUTHORIZED", "강등된 운영자 기존 세션")
    expect(admin.call("PATCH", f"/api/admin/users/{view_u['id']}", {"enabled": False}), 200)
    expect(viewer.call("GET", "/api/auth/me"), 401, "UNAUTHORIZED", "비활성화된 사용자 기존 세션")
    expect(viewer.login(VIEW_USER, PW), 401, "ACCOUNT_DISABLED", "비활성 로그인")
    ok("역할 강등·비활성화 즉시 기존 세션 401, 비활성 계정 로그인 거절")

    step("11. 장애 격리")
    docker("stop", COMPUTE_CONTAINER)
    try:
        expect(admin.call("GET", "/api/stats/ultrasonic?period=all"), 200, what="compute 중지 중 통계")
        expect(admin.call("GET", "/api/models"), 200, what="compute 중지 중 모델 목록")
        assert expect(admin.call("GET", "/api/models/status"), 200)["aiServer"]["reachable"] is False
        expect(admin.call("POST", "/api/analysis/ultrasonic", {"packetIds": u1_ids[:1]}), 503, "UPSTREAM_ERROR", "compute 중지 중 계산")
        ok("compute-ai 중지: 통계·모델 목록·상태 200, 계산만 503 ProblemDetail")
    finally:
        docker("start", COMPUTE_CONTAINER)

    before = packet_count(U1)
    docker("stop", SPRING_CONTAINER)
    try:
        publish(ultra_packets(U1, 3, 94000))
        wait_until("spring-api 중지 중 ingestor 수집", lambda: packet_count(U1) == before + 3, timeout_s=30)
        ok("spring-api 중지 중에도 ingestor 수집·저장 계속(+3건)")
    finally:
        docker("start", SPRING_CONTAINER)
    wait_until("spring-api 재기동", lambda: anon.call("GET", "/api/health/ready")[0] == 200, timeout_s=120, interval_s=1.0)
    me2 = expect(admin.call("GET", "/api/auth/me"), 200, what="재기동 후 기존 세션")
    assert me2["username"] == ADMIN_USER
    ok("spring-api 재기동 후 기존 로그인 세션 유지(Spring Session JDBC)")
    wait_until("compute-ai 복귀", lambda: expect(admin.call("GET", "/api/models/status"), 200)["aiServer"]["reachable"], timeout_s=120, interval_s=2.0)

    step("정리")
    db_query(f"DELETE FROM sensor_placement WHERE mac IN ('{U1}','{U2}')")
    for pid in (p1["id"], p2["id"]):
        expect(admin.call("DELETE", f"/api/site/plans/{pid}"), 200)
    for gid in (line["id"], site["id"], other["id"]):
        expect(admin.call("DELETE", f"/api/admin/groups/{gid}"), 200)
    ok("테스트 평면도·그룹 삭제")

    print("\nALL PHASE 3 CHECKS PASSED", flush=True)
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except AssertionError as exc:
        print(f"\nFAILED: {exc}", flush=True)
        sys.exit(1)
