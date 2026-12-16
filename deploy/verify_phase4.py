"""Phase 4 (React 화면 · 단일 오리진 서빙) 통합 검증 스크립트.

실제 Docker 스택(spring-api 이미지에 frontend-react 빌드 결과 포함)에 HTTP로 요청해
아키텍처 7장 Phase 4 완료 기준을 확인한다.

  1. 단일 오리진 서빙: 화면 경로(/, /site, /models/... 새로고침) → index.html(no-cache),
     /assets/* 해시 파일 1년 immutable 캐시, 없는 asset 404, 없는 /api 경로는 HTML이 아니라 ProblemDetail
  2. index.html이 외부 오리진을 참조하지 않음(같은 오리진 /assets만)
  3. 화면과 같은 방식의 로그인(XSRF-TOKEN 쿠키 → X-XSRF-TOKEN 헤더) 후, 각 화면이 처음 불러오는 API가
     모두 200이고 화면이 기대하는 응답 필드가 있음(계약 점검)
  4. 역할별 화면 API 접근: VIEWER는 수신 모니터·사용자 관리 API 403, 조회 API 200
  5. 장애 격리: spring-api와 compute-ai를 함께 중지해도 ingestor 수집·저장 계속,
     재기동 후 화면 다시 서빙 + 기존 로그인 세션 유지

실행 전제: deploy/docker-compose.yml 전체 스택 기동 (docker compose up -d --build)
  python deploy/verify_phase4.py
"""

from __future__ import annotations

import re
import sys

from verify_phase3 import (
    ADMIN_PW,
    ADMIN_USER,
    COMPUTE_CONTAINER,
    SPRING_CONTAINER,
    Client,
    db_query,
    docker,
    expect,
    ok,
    packet_count,
    publish,
    step,
    ultra_packets,
    wait_until,
)

U4 = "TESTP4ULTRA01"
VIEW_USER, PW = "p4_viewer", "p4-pass-1234"

SPA_ROUTES = ["/", "/login", "/site", "/monitor", "/analysis", "/models", "/models/12", "/stats",
              "/devices", "/admin", "/admin/users", "/settings"]


def header(h, name: str) -> str:
    return (h.get(name) or "").lower()


def main() -> int:
    anon = Client("anon")
    admin = Client("admin")
    viewer = Client("viewer")

    step("0. 준비")
    wait_until("spring-api ready", lambda: anon.call("GET", "/api/health/ready")[0] == 200, timeout_s=120)
    for sql in (
        f"DELETE FROM measurement WHERE mac = '{U4}'",
        f"DELETE FROM packet WHERE mac = '{U4}'",
        f"DELETE FROM device WHERE mac = '{U4}'",
        f"DELETE FROM app_user WHERE username IN ('{VIEW_USER}', 'p4_custom')",
        "DELETE FROM app_role WHERE code = 'P4_CUSTOM'",
        "UPDATE app_user SET failed_login_count = 0, locked_until = NULL, enabled = TRUE, role = 'ADMIN' "
        f"WHERE username = '{ADMIN_USER}'",
    ):
        db_query(sql)
    ok("테스트 데이터 정리")

    step("1. 단일 오리진 서빙 (spring-api가 frontend-react dist 제공)")
    index_html = ""
    for path in SPA_ROUTES:
        st, h, raw = anon.raw("GET", path, None, {})
        assert st == 200, f"{path}: 200 예상, 실제 {st}"
        assert header(h, "Content-Type").startswith("text/html"), f"{path}: text/html 아님 {h.get('Content-Type')}"
        assert "no-cache" in header(h, "Cache-Control"), f"{path}: index.html은 no-cache여야 함 {h.get('Cache-Control')}"
        body = raw.decode("utf-8")
        assert '<div id="root"></div>' in body, f"{path}: SPA index.html 아님"
        index_html = body
    ok(f"화면 경로 {len(SPA_ROUTES)}개(새로고침·딥링크 포함) → index.html, Cache-Control no-cache, 로그인 없이 제공")

    assets = re.findall(r'(?:src|href)="(/assets/[^"]+)"', index_html)
    assert any(a.endswith(".js") for a in assets) and any(a.endswith(".css") for a in assets), f"asset 참조 없음 {assets}"
    for a in assets:
        st, h, raw = anon.raw("GET", a, None, {})
        assert st == 200 and len(raw) > 0, f"{a}: {st}"
        cc = header(h, "Cache-Control")
        assert "immutable" in cc and "max-age=31536000" in cc, f"{a}: 캐시 헤더 {cc}"
        ctype = header(h, "Content-Type")
        assert ("javascript" in ctype) if a.endswith(".js") else ("css" in ctype), f"{a}: Content-Type {ctype}"
    ok(f"/assets 해시 파일 {len(assets)}개: 200 · max-age=1년 immutable · 올바른 Content-Type")

    st, h, _ = anon.raw("GET", "/assets/no-such-file-p4.js", None, {})
    assert st == 404, f"없는 asset: 404 예상, 실제 {st}"
    st, h, _ = anon.raw("GET", "/favicon.svg", None, {})
    assert st == 200 and "svg" in header(h, "Content-Type"), f"favicon {st}"
    ok("없는 asset은 index.html로 덮지 않고 404, favicon 200")

    step("2. 외부 오리진 참조 없음")
    external = re.findall(r'(?:src|href)="(https?:)?//[^"]+"', index_html)
    assert not external, f"index.html이 외부 오리진을 참조: {external}"
    ok("index.html의 스크립트·스타일·아이콘은 모두 같은 오리진")

    step("3. 화면 방식 로그인 + 화면별 초기 API 계약")
    expect(anon.call("GET", "/api/auth/me"), 401, "UNAUTHORIZED", "미로그인 /me")
    expect(anon.call("GET", "/api/no-such-api"), 401, "UNAUTHORIZED", "미로그인 없는 API")
    # 화면(api/client.ts)과 같은 순서: csrf 쿠키 확보 → 로그인 → 새 csrf
    admin.call("GET", "/api/auth/csrf")
    assert admin.cookie("XSRF-TOKEN"), "XSRF-TOKEN 쿠키 없음"
    me = expect(admin.call("POST", "/api/auth/login", {"username": ADMIN_USER, "password": ADMIN_PW}), 200, what="로그인")
    assert me["role"] == "ADMIN"
    admin.call("GET", "/api/auth/csrf")
    st, body = admin.call("POST", "/api/site/events/ack", {"ids": []}, csrf=False)
    assert st == 403, f"CSRF 헤더 없는 변경 요청은 403이어야 함: {st} {body}"
    st, h, raw = admin.raw("GET", "/api/no-such-api", None, {})
    assert st == 404 and "json" in header(h, "Content-Type") and b'"code"' in raw, f"없는 API: {st} {header(h, 'Content-Type')}"
    ok("CSRF 쿠키→헤더 로그인 성공, 헤더 없는 변경 요청 403, 없는 /api 경로는 HTML이 아닌 ProblemDetail 404")

    publish(ultra_packets(U4, 2, 95000))
    wait_until("테스트 패킷 적재", lambda: packet_count(U4) == 2)
    db_query(f"UPDATE device SET display_name = 'P4 초음파', visible = TRUE WHERE mac = '{U4}'")  # 현장 현황은 이름 있는 센서만

    contracts: list[tuple[str, set[str]]] = [
        ("/api/auth/me", {"username", "role", "displayName", "allMacs"}),
        ("/api/site/status", {"sensors", "counts", "receiver"}),
        ("/api/site/plans", {"plans", "placements"}),
        ("/api/site/events?limit=100", {"items"}),
        (f"/api/site/events?includeAcked=true&limit=8&mac={U4}", {"items"}),
        ("/api/monitor/state", {"connected", "logs"}),
        ("/api/monitor/view", {"options"}),
        ("/api/devices", {"items"}),
        ("/api/devices?named=true", {"items"}),
        (f"/api/devices/{U4}", {"mac", "displayName", "lastSensor", "kindView"}),
        ("/api/analysis/defaults", {"options"}),
        (f"/api/analysis/sets?mac={U4}", {"sensorType", "packets"}),
        ("/api/analysis/ultrasonic-db", set()),
        ("/api/analysis/mems-correction", set()),
        ("/api/models/status", {"aiServer"}),
        (f"/api/models?mac={U4}", {"items", "activeModelId"}),
        (f"/api/models/packets?mac={U4}&page=1&size=20", {"total", "page", "pages", "size", "rows"}),
        (f"/api/models/history?mac={U4}&source=manual&page=1&size=20", {"total", "rows"}),
        ("/api/stats/status", {"rebuilding", "computeAvailable"}),
        ("/api/stats/vibration?period=24h", set()),
        ("/api/stats/ultrasonic?period=7d", set()),
        ("/api/stats/ultrasonic/baseline", {"days", "starts"}),
        ("/api/stats/vibration/profiles", {"active", "latest", "items"}),
        ("/api/admin/users", {"items"}),
        ("/api/admin/groups", {"items"}),
        ("/api/admin/roles", {"items", "catalog"}),
        ("/api/admin/audit-logs?size=50", {"items", "total", "page", "size"}),
        ("/api/settings/retention", {"days"}),
        ("/api/import/csv/status", set()),
    ]
    for path, keys in contracts:
        body = expect(admin.call("GET", path), 200, what=path)
        if keys:
            assert isinstance(body, dict) and keys <= set(body), f"{path}: 필드 {keys - set(body or {})} 없음"
    site = admin.call("GET", "/api/site/status")[1]
    assert any(s["mac"] == U4 for s in site["sensors"]), "현장 현황에 새 센서가 보이지 않음"
    pk = admin.call("GET", f"/api/models/packets?mac={U4}&page=1&size=20")[1]
    assert pk["total"] == 2 and {"id", "receivedAt"} <= set(pk["rows"][0]), f"패킷 행 형식 {pk['rows'][:1]}"
    ok(f"화면 초기 조회 API {len(contracts)}개 200 + 화면이 쓰는 응답 필드 존재")

    step("4. 역할별 화면 API 접근 (VIEWER)")
    expect(admin.call("POST", "/api/admin/users", {
        "username": VIEW_USER, "password": PW, "displayName": "P4 뷰어", "role": "VIEWER", "groupIds": []}), 200, what="뷰어 생성")
    vme = expect(viewer.login(VIEW_USER, PW), 200, what="뷰어 로그인")
    assert vme["role"] == "VIEWER"
    vpages = set(vme.get("allowedPages") or [])
    for path in ("/api/monitor/state", "/api/admin/users", "/api/admin/audit-logs"):
        expect(viewer.call("GET", path), 403, "FORBIDDEN_ROLE", f"VIEWER {path}")
    expect(viewer.call("POST", "/api/monitor/command", {"macs": [U4], "kind": "ULTRASONIC", "action": "query"}), 403,
           "FORBIDDEN_ROLE", "VIEWER 명령")
    for path in ("/api/site/status", "/api/devices", "/api/stats/status"):
        expect(viewer.call("GET", path), 200, what=f"VIEWER {path}")
    if vpages & {"models.data", "models.infer", "models.manage", "settings.models"}:
        expect(viewer.call("GET", "/api/models/status"), 200, what="VIEWER /api/models/status")
    else:
        expect(viewer.call("GET", "/api/models/status"), 403, "FORBIDDEN_ROLE", "VIEWER 미허용 /api/models/status")
    ok("VIEWER: 모니터·명령·관리 API 403(화면 메뉴도 숨김), 허용 조회 API 200")

    # 동적 역할(app_role) 및 세부 탭 권한 차단(PagePermissionInterceptor)
    expect(admin.call("POST", "/api/admin/roles", {
        "code": "P4_CUSTOM", "name": "P4 제한역할", "description": "현황과 내계정만",
        "canOperate": False, "allowedPages": ["site", "settings.account"],
    }), 200, what="커스텀 역할 생성")
    expect(admin.call("POST", "/api/admin/users", {
        "username": "p4_custom", "password": PW, "displayName": "P4 제한사용자", "role": "P4_CUSTOM", "groupIds": [],
    }), 200, what="커스텀 사용자 생성")
    custom = Client("custom")
    cme = expect(custom.login("p4_custom", PW), 200, what="커스텀 로그인")
    assert set(cme.get("allowedPages") or []) == {"site", "settings.account"}, cme
    expect(custom.call("GET", "/api/site/status"), 200, what="커스텀 현황 허용")
    expect(custom.call("GET", "/api/analysis/defaults"), 403, "FORBIDDEN_ROLE", "커스텀 분석 차단")
    expect(custom.call("GET", "/api/stats/status"), 403, "FORBIDDEN_ROLE", "커스텀 통계 차단")
    ok("동적 역할(P4_CUSTOM): 허용 메뉴(site) 200, 미허용 메뉴(analysis/stats) 403 FORBIDDEN_ROLE")

    step("5. 장애 격리: spring-api + compute-ai 동시 중지 중 수집 지속")
    before = packet_count(U4)
    docker("stop", SPRING_CONTAINER, COMPUTE_CONTAINER)
    try:
        publish(ultra_packets(U4, 3, 96000))
        wait_until("spring·AI 중지 중 수집", lambda: packet_count(U4) == before + 3, timeout_s=30)
        ok("화면·API·AI가 모두 내려가도 ingestor 수집·저장 계속(+3건)")
    finally:
        docker("start", COMPUTE_CONTAINER, SPRING_CONTAINER)
    wait_until("spring-api 재기동", lambda: anon.call("GET", "/api/health/ready")[0] == 200, timeout_s=150, interval_s=1.0)
    st, h, raw = anon.raw("GET", "/site", None, {})
    assert st == 200 and b'<div id="root"></div>' in raw, "재기동 후 화면 서빙 안 됨"
    me2 = expect(admin.call("GET", "/api/auth/me"), 200, what="재기동 후 기존 세션")
    assert me2["username"] == ADMIN_USER
    pk2 = expect(admin.call("GET", f"/api/models/packets?mac={U4}&page=1&size=20"), 200)
    assert pk2["total"] == 5, f"중지 중 수집분이 화면 조회에 안 보임: {pk2['total']}"
    ok("재기동 후 화면 서빙 복귀, 기존 로그인 세션 유지, 중지 중 수집분 조회됨(5건)")
    wait_until("compute-ai 복귀", lambda: admin.call("GET", "/api/models/status")[1]["aiServer"]["reachable"],
               timeout_s=120, interval_s=2.0)

    step("정리")
    for sql in (
        f"DELETE FROM app_user WHERE username IN ('{VIEW_USER}', 'p4_custom')",
        "DELETE FROM app_role WHERE code = 'P4_CUSTOM'",
        f"DELETE FROM measurement WHERE mac = '{U4}'",
        f"DELETE FROM packet WHERE mac = '{U4}'",
        f"DELETE FROM device WHERE mac = '{U4}'",
    ):
        db_query(sql)
    ok("테스트 사용자·패킷 삭제")

    print("\nALL PHASE 4 CHECKS PASSED", flush=True)
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except AssertionError as exc:
        print(f"\nFAILED: {exc}", flush=True)
        sys.exit(1)
