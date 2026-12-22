"""Phase C 검증: 실시간 모니터 WebSocket(`/ws/monitor`) — 개발 Compose 스택 대상.

    cd deploy && python verify_phase_c.py          (pip: websockets, paho-mqtt)

확인 항목 (통합-설계-보완사항 8장 Phase C 검증 기준)
1. 핸드셰이크: 미로그인 401 · 조작 권한 없는 계정 403 · 다른 출처(Origin) 거절
2. 권한이 다른 두 사용자 동시 접속: 운영자(그룹 A)는 다른 그룹 MAC을 어떤 메시지에서도 보지 못한다. 관리자는 둘 다.
3. 구독(subscribe): 허용 MAC은 그래프(graph/state) 수신, 다른 그룹 MAC 구독은 FORBIDDEN_MAC
4. 로그아웃하면 그 세션의 소켓이 바로(3초 안) 4401로 닫힌다(로그아웃 시 즉시 재확인)
5. spring-api 중지 중에도 ingestor 수집·저장 계속, 재기동 후 이벤트 푸시 자동 복구
"""

from __future__ import annotations

import asyncio
import json
import subprocess
import sys
import time
import urllib.request
from typing import Any

import websockets

from _verify_common import (
    ADMIN_PW,
    ADMIN_USER,
    INGESTOR_URL,
    INTERNAL_TOKEN,
    SPRING_URL,
    Client,
    db_query,
    expect,
    ok,
    publish,
    step,
    ultra_packets,
    wait_until,
    SPRING_CONTAINER,
)

C1, C2 = "TESTPCU1", "TESTPCU2"
OP_USER, VIEW_USER, PW = "pc_operator", "pc_viewer", "pc-pass-1234"
WS_URL = SPRING_URL.replace("http://", "ws://").replace("https://", "wss://") + "/ws/monitor"


def ws_headers(client: Client | None, origin: str = SPRING_URL) -> dict[str, str]:
    h = {"Origin": origin}
    if client is not None:
        sid = client.cookie("JSESSIONID")
        if sid:
            h["Cookie"] = f"JSESSIONID={sid}"
    return h


async def handshake_status(client: Client | None, origin: str = SPRING_URL) -> int:
    try:
        async with websockets.connect(WS_URL, additional_headers=ws_headers(client, origin), open_timeout=5):
            return 101
    except websockets.exceptions.InvalidStatus as exc:
        return exc.response.status_code


async def collect(client: Client, subscribe: str, seconds: float, during=None) -> list[dict[str, Any]]:
    """소켓을 열고 subscribe 후 `seconds` 동안 받은 메시지를 모은다. `during`은 열린 뒤 실행할 동기 함수."""
    got: list[dict[str, Any]] = []
    async with websockets.connect(WS_URL, additional_headers=ws_headers(client), open_timeout=5, max_size=8 * 1024 * 1024) as ws:
        await ws.send(json.dumps({"type": "subscribe", "mac": subscribe}))
        if during is not None:
            await asyncio.get_running_loop().run_in_executor(None, during)
        end = time.monotonic() + seconds
        while time.monotonic() < end:
            try:
                raw = await asyncio.wait_for(ws.recv(), timeout=max(0.05, end - time.monotonic()))
            except asyncio.TimeoutError:
                break
            got.append(json.loads(raw))
    return got


async def two_users(admin: Client, op: Client) -> tuple[list, list]:
    def send_packets() -> None:
        time.sleep(1.5)
        publish(ultra_packets(C1, 2, 71000) + ultra_packets(C2, 2, 72000))

    return await asyncio.gather(collect(admin, "", 6.0, send_packets), collect(op, "", 6.0))


async def forbidden_subscribe(op: Client) -> dict[str, Any] | None:
    async with websockets.connect(WS_URL, additional_headers=ws_headers(op), open_timeout=5, max_size=8 * 1024 * 1024) as ws:
        await ws.send(json.dumps({"type": "subscribe", "mac": C2}))
        end = time.monotonic() + 4
        while time.monotonic() < end:
            msg = json.loads(await asyncio.wait_for(ws.recv(), timeout=4))
            if msg.get("type") == "error":
                return msg
    return None


async def closed_after_logout(op: Client, relogin: Client) -> float:
    async with websockets.connect(WS_URL, additional_headers=ws_headers(op), open_timeout=5, max_size=8 * 1024 * 1024) as ws:
        t0 = time.monotonic()
        await asyncio.get_running_loop().run_in_executor(None, lambda: expect(op.call("POST", "/api/auth/logout"), 200, what="로그아웃"))
        try:
            while True:
                await asyncio.wait_for(ws.recv(), timeout=10)
        except websockets.exceptions.ConnectionClosed as exc:
            assert exc.rcvd is not None and exc.rcvd.code == 4401, f"닫힘 코드 4401 예상, 실제 {exc.rcvd}"
            return time.monotonic() - t0


def ingestor_health() -> dict[str, Any]:
    with urllib.request.urlopen(f"{INGESTOR_URL}/health/ready", timeout=5) as r:
        return json.loads(r.read())


def cleanup() -> None:
    for sql in (
        f"DELETE FROM packet WHERE mac IN ('{C1}','{C2}')",
        f"DELETE FROM sensor_config WHERE mac IN ('{C1}','{C2}')",
        f"DELETE FROM site_state WHERE mac IN ('{C1}','{C2}')",
        f"DELETE FROM device WHERE mac IN ('{C1}','{C2}')",
        "DELETE FROM sensor_group WHERE name LIKE 'PC-%'",
        f"DELETE FROM app_user WHERE username IN ('{OP_USER}', '{VIEW_USER}')",
    ):
        db_query(sql)


def main() -> int:
    admin, op, viewer, anon = Client("admin"), Client("op"), Client("viewer"), Client("anon")
    cleanup()
    req = urllib.request.Request(
        f"{INGESTOR_URL}/internal/ingestor/connect",
        data=json.dumps({"host": "mosquitto", "port": 1883, "topic": "V/#,D/#", "qos": 1, "csv_enabled": False}).encode(),
        headers={"Content-Type": "application/json", "X-Internal-Token": INTERNAL_TOKEN}, method="POST")
    urllib.request.urlopen(req, timeout=15).read()
    publish(ultra_packets(C1, 1, 70000) + ultra_packets(C2, 1, 70100))  # device 행 생성
    wait_until("장치 2대 등록", lambda: int(db_query(f"SELECT COUNT(*) FROM device WHERE mac IN ('{C1}','{C2}')")) == 2)

    expect(admin.login(ADMIN_USER, ADMIN_PW), 200, what="관리자 로그인")
    g1 = expect(admin.call("POST", "/api/admin/groups", {"name": "PC-G1"}), 200)
    g2 = expect(admin.call("POST", "/api/admin/groups", {"name": "PC-G2"}), 200)
    expect(admin.call("PUT", f"/api/admin/groups/{g1['id']}/devices", {"macs": [C1]}), 200)
    expect(admin.call("PUT", f"/api/admin/groups/{g2['id']}/devices", {"macs": [C2]}), 200)
    expect(admin.call("POST", "/api/admin/users", {"username": OP_USER, "password": PW, "displayName": "PC 운영자",
                                                   "role": "OPERATOR", "groupIds": [g1["id"]]}), 200)
    expect(admin.call("POST", "/api/admin/users", {"username": VIEW_USER, "password": PW, "displayName": "PC 뷰어",
                                                   "role": "VIEWER", "groupIds": [g1["id"]]}), 200)
    expect(op.login(OP_USER, PW), 200, what="운영자 로그인")
    expect(viewer.login(VIEW_USER, PW), 200, what="뷰어 로그인")

    step("1. 핸드셰이크 인증·권한")
    assert asyncio.run(handshake_status(None)) == 401
    assert asyncio.run(handshake_status(viewer)) == 403
    assert asyncio.run(handshake_status(admin, origin="http://evil.example")) == 403
    assert asyncio.run(handshake_status(admin)) == 101
    ok("미로그인 401 · VIEWER 403 · 다른 출처 403 · 관리자 101")

    step("2. 권한이 다른 두 사용자 동시 접속")
    adm_msgs, op_msgs = asyncio.run(two_users(admin, op))
    op_text = json.dumps(op_msgs, ensure_ascii=False)
    assert C2 not in op_text, "운영자 메시지에 다른 그룹 MAC이 보이면 안 된다"
    op_chips = {c["mac"] for m in op_msgs if m["type"] == "events" for c in m["chips"]}
    adm_chips = {c["mac"] for m in adm_msgs if m["type"] == "events" for c in m["chips"]}
    assert C1 in op_chips, f"운영자 칩 {op_chips}"
    assert {C1, C2} <= adm_chips, f"관리자 칩 {adm_chips}"
    assert any(m["type"] == "state" for m in op_msgs), "접속 직후 전체 스냅샷"
    types = sorted({m["type"] for m in adm_msgs})
    ok(f"운영자: 칩 {sorted(op_chips)}, 메시지 {len(op_msgs)}건에 {C2} 0회 · 관리자: 칩 {sorted(adm_chips)}, 종류 {types}")

    step("3. 구독")
    msgs = asyncio.run(collect(op, C1, 4.0, lambda: (time.sleep(1.2), publish(ultra_packets(C1, 1, 73000)))))
    graph = [m for m in msgs if m["type"] in ("graph", "state") and (m.get("data") or {}).get("target") == C1]
    assert graph and (graph[-1]["data"].get("latest_ultrasonic") or {}).get("kind") == "ultrasonic", "구독 MAC 그래프"
    err = asyncio.run(forbidden_subscribe(op))
    assert err and err.get("code") == "FORBIDDEN_MAC", err
    ok(f"{C1} 구독 → 그래프 {len(graph)}건 · {C2} 구독 → FORBIDDEN_MAC")

    step("4. 로그아웃 시 소켓 종료")
    took = asyncio.run(closed_after_logout(op, admin))
    assert took < 3.0, f"로그아웃 뒤 소켓이 바로 닫히지 않음: {took:.1f}초"
    ok(f"로그아웃 {took:.2f}초 뒤 4401로 닫힘")

    step("5. spring-api 중지 중 수집 지속 · 재기동 후 푸시 복구")
    before = int(db_query(f"SELECT COUNT(*) FROM packet WHERE mac='{C1}'"))
    subprocess.run(["docker", "stop", SPRING_CONTAINER], check=True, capture_output=True)
    try:
        publish(ultra_packets(C1, 3, 74000))
        wait_until("중지 중 저장", lambda: int(db_query(f"SELECT COUNT(*) FROM packet WHERE mac='{C1}'")) == before + 3)
        failures = ingestor_health()["live_push"]["failures"]
        assert failures >= 1, "푸시 실패를 기록하고 버려야 한다"
    finally:
        subprocess.run(["docker", "start", SPRING_CONTAINER], check=True, capture_output=True)
    wait_until("spring-api 복귀", lambda: urllib.request.urlopen(f"{SPRING_URL}/api/health/ready", timeout=3).status == 200, 120)
    sent0 = ingestor_health()["live_push"]["sent"]
    publish(ultra_packets(C1, 1, 75000))
    wait_until("푸시 복구", lambda: ingestor_health()["live_push"]["sent"] > sent0, 30)
    ok(f"중지 중 +3건 저장, 푸시 실패 {failures}회 기록 후 자동 복구")

    step("정리")
    cleanup()
    ok("테스트 사용자·그룹·패킷 삭제")
    print("\nALL PHASE C CHECKS PASSED")
    return 0


if __name__ == "__main__":
    sys.exit(main())
