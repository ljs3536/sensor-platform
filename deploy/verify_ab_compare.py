"""옛 버전과 새 버전 spring-api의 응답 형식을 비교한다(VO/DTO 전환 같은 구조 변경 검증용).

같은 DB를 보는 두 서버에 같은 요청을 보내 상태 코드와 JSON을 비교한다. 데이터를 바꾸는 요청은 보내지 않는다
(로그인과 POST 계산 요청만 사용. 로그인은 감사 로그 1건을 남긴다).

    python verify_ab_compare.py dump  http://127.0.0.1:8090 out.json          # 한 서버 응답을 저장
    python verify_ab_compare.py compare http://127.0.0.1:8090 http://127.0.0.1:18090

비교 규칙: 키 누락·추가, null과 값, 불리언과 숫자(True와 1)를 구분한다. 1과 1.0은 같게 본다.
경과 시간처럼 매번 달라지는 값(VOLATILE)은 형식만 비교한다.
"""

from __future__ import annotations

import http.cookiejar
import json
import os
import sys
import urllib.error
import urllib.parse
import urllib.request
from typing import Any

ADMIN_USER = os.getenv("INIT_ADMIN_USERNAME", "admin")
ADMIN_PW = os.getenv("INIT_ADMIN_PASSWORD", "admin1234!")

# 요청할 때마다 달라지는 값: 형식(자료형)만 비교
VOLATILE = {
    "ageS", "staleSeconds", "lastCheckedAt", "elapsedSeconds", "token", "beatAt", "alive", "timestamp", "instance",
    "lastLoginAt", "contentBase64", "uptimeSeconds", "checkedAt", "lastRunAt", "serverTime", "now",
}


class Http:
    def __init__(self, base: str) -> None:
        self.base = base
        self.jar = http.cookiejar.CookieJar()
        self.opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(self.jar))

    def call(self, method: str, path: str, body: Any = None) -> tuple[int, Any]:
        headers = {}
        data = None
        if body is not None:
            data = json.dumps(body).encode()
            headers["Content-Type"] = "application/json"
        if method != "GET":
            for c in self.jar:
                if c.name == "XSRF-TOKEN":
                    headers["X-XSRF-TOKEN"] = c.value or ""
        req = urllib.request.Request(self.base + path, data=data, headers=headers, method=method)
        try:
            with self.opener.open(req, timeout=120) as r:
                code, raw, ctype = r.status, r.read(), r.headers.get("Content-Type", "")
        except urllib.error.HTTPError as e:
            code, raw, ctype = e.code, e.read(), e.headers.get("Content-Type", "")
        if "json" in ctype:
            return code, json.loads(raw.decode("utf-8")) if raw else None
        return code, {"_binary": True, "contentType": ctype, "size": len(raw)}

    def login(self) -> None:
        self.call("GET", "/api/auth/csrf")
        code, res = self.call("POST", "/api/auth/login", {"username": ADMIN_USER, "password": ADMIN_PW})
        assert code == 200, f"로그인 실패 {self.base}: {code} {res}"
        self.call("GET", "/api/auth/csrf")


def q(**kw: Any) -> str:
    return "?" + urllib.parse.urlencode(kw)


def build_requests(h: Http) -> list[tuple[str, str, Any]]:
    """A 서버의 데이터로 실제 있는 ID·MAC을 골라 요청 목록을 만든다."""
    reqs: list[tuple[str, str, Any]] = []

    def get(p: str) -> None:
        reqs.append(("GET", p, None))

    def post(p: str, b: Any) -> None:
        reqs.append(("POST", p, b))

    for p in ("/api/auth/me", "/api/health/live", "/api/health/ready", "/api/site/plans", "/api/site/status",
              "/api/site/events?includeAcked=true&limit=20", "/api/site/events", "/api/devices", "/api/devices?named=true",
              "/api/devices?unassigned=true", "/api/devices?sensorType=ADXL", "/api/analysis/defaults",
              "/api/analysis/ultrasonic-db", "/api/analysis/mems-correction", "/api/admin/users", "/api/admin/groups",
              "/api/admin/audit-logs?size=20", "/api/admin/audit-logs?size=5&page=1&action=LOGIN", "/api/admin/roles",
              "/api/settings/retention", "/api/models", "/api/models?domain=all", "/api/models?domain=vibration",
              "/api/models/status", "/api/models/vib-settings", "/api/models/history?size=20",
              "/api/models/history?domain=vibration&size=20", "/api/models/history?source=manual&anomaly=Y",
              "/api/models/99999999", "/api/devices/ZZZZ00000000", "/api/monitor/state", "/api/monitor/view",
              "/api/import/csv/status", "/api/stats/status", "/api/stats/exclusions", "/api/stats/vibration/profiles",
              "/api/stats/vibration", "/api/stats/ultrasonic", "/api/analysis/sets", "/api/models/packets",
              "/api/site/events?mac=NOPE", "/api/devices/BAD!MAC/photo"):
        get(p)

    def data(p: str) -> Any:
        code, res = h.call("GET", p)
        return res if code == 200 else {}

    devices = data("/api/devices").get("items", [])
    by_type: dict[str, list[str]] = {}
    for d in devices:
        by_type.setdefault(str(d.get("lastSensor") or "").upper(), []).append(d["mac"])
    for d in devices[:6]:
        mac = d["mac"]
        get(f"/api/devices/{mac}")
        get(f"/api/devices/{mac}/vib-models")
        get(f"/api/devices/{mac}/photo")
        get("/api/models" + q(mac=mac, domain="all"))
        get("/api/site/events" + q(mac=mac, includeAcked="true"))
        get("/api/stats/exclusions" + q(mac=mac))
        get("/api/analysis/sets" + q(mac=mac, limit=5))
    for mac in by_type.get("ULTRASONIC", [])[:3]:
        for extra in ({}, {"ids": 1}, {"analyzed": "Y"}, {"anomaly": "Y"}, {"scoreMin": 0.1}, {"hideExcluded": 0},
                      {"analyzed": "N", "size": 3}):
            get("/api/models/packets" + q(mac=mac, **extra))
        get("/api/analysis/sets" + q(mac=mac, sensorType="ULTRASONIC", limit=5))
        for p in ("/api/stats/ultrasonic", "/api/stats/ultrasonic/baseline"):
            get(p + q(mac=mac))
        rows = data("/api/models/packets" + q(mac=mac, size=3)).get("rows", [])
        ids = [r["id"] for r in rows]
        for pid in ids[:2]:
            get(f"/api/models/packets/{pid}")
            get(f"/api/stats/exclusions/packet/{pid}")
        if ids:
            post("/api/analysis/ultrasonic", {"packetIds": ids})
    for st in ("ADXL", "PIEZO"):
        for mac in by_type.get(st, [])[:3]:
            for extra in ({}, {"ids": 1}, {"analyzed": "Y"}, {"anomaly": "N"}, {"hideExcluded": 0}):
                get("/api/models/vib-samples" + q(mac=mac, sensorType=st, **extra))
            get("/api/stats/vibration" + q(mac=mac))
            sets = data("/api/analysis/sets" + q(mac=mac, sensorType=st, limit=4))
            groups = [s["packetIds"] for s in sets.get("sets", []) if s.get("packetIds")]
            groups += [[p["id"]] for p in sets.get("packets", [])]
            samples = data("/api/models/vib-samples" + q(mac=mac, sensorType=st, size=3)).get("rows", [])
            for s in samples[:2]:
                if st == "ADXL":
                    get("/api/models/vib-samples/history" + q(mac=mac, setKey=s["setKey"]))
                else:
                    get("/api/models/vib-samples/history" + q(packetId=s["packetId"]))
                    get(f"/api/stats/exclusions/packet/{s['packetId']}")
            if groups:
                post("/api/analysis/vibration", {"packetIds": groups[0], "options": {}})
                post("/api/analysis/vibration", {"groups": groups, "index": 1, "mode": "psd", "options": {}})
                post("/api/analysis/vibration/history", {"groups": groups, "options": {}})
    for m in data("/api/models" + q(domain="all")).get("items", [])[:12]:
        get(f"/api/models/{m['id']}")
        get(f"/api/models/{m['id']}/packets")
        get(f"/api/models/train/{m['id']}")
        if m.get("sensorDomain") != "vibration":
            get("/api/models/history" + q(modelId=m["id"], size=5))
    for g in data("/api/admin/groups").get("items", [])[:5]:
        get(f"/api/admin/groups/{g['id']}/devices")
    for u in ("/api/analysis/sets?mac=ZZ&sensorType=BAD", "/api/models/packets?mac=TEST&scoreMin=abc"):
        get(u)
    post("/api/analysis/vibration", {})
    post("/api/analysis/vibration", {"groups": "x"})
    post("/api/analysis/ultrasonic", {"packetIds": ["abc"]})
    post("/api/models/infer", {})
    return reqs


def kind(v: Any) -> str:
    if v is None:
        return "null"
    if isinstance(v, bool):
        return "bool"
    if isinstance(v, (int, float)):
        return "number"
    return type(v).__name__


def diff(a: Any, b: Any, path: str, key: str, out: list[str]) -> None:
    if len(out) > 30:
        return
    ka, kb = kind(a), kind(b)
    if ka != kb:
        out.append(f"{path}: {ka} {str(a)[:60]!r} != {kb} {str(b)[:60]!r}")
        return
    if key in VOLATILE:
        return
    if isinstance(a, dict):
        for k in a.keys() | b.keys():
            if k not in a:
                out.append(f"{path}.{k}: 새 키(옛 응답에 없음) = {str(b[k])[:60]!r}")
            elif k not in b:
                out.append(f"{path}.{k}: 빠진 키(옛 값 {str(a[k])[:60]!r})")
            else:
                diff(a[k], b[k], f"{path}.{k}", k, out)
    elif isinstance(a, list):
        if len(a) != len(b):
            out.append(f"{path}: 길이 {len(a)} != {len(b)}")
        for i, (x, y) in enumerate(zip(a, b)):
            diff(x, y, f"{path}[{i}]", key, out)
    elif ka == "number":
        if a != b and abs(a - b) > 1e-9 * max(1.0, abs(a), abs(b)):
            out.append(f"{path}: {a!r} != {b!r}")
    elif a != b:
        out.append(f"{path}: {str(a)[:80]!r} != {str(b)[:80]!r}")


def main() -> int:
    mode = sys.argv[1]
    a = Http(sys.argv[2])
    a.login()
    if mode == "dump":
        reqs = build_requests(a)
        out = [{"method": m, "path": p, "body": b, "response": a.call(m, p, b)} for m, p, b in reqs]
        json.dump(out, open(sys.argv[3], "w", encoding="utf-8"), ensure_ascii=False, indent=1)
        print(f"{len(out)}건 저장")
        return 0
    b = Http(sys.argv[3])
    b.login()
    reqs = build_requests(a)
    bad = 0
    for m, p, body in reqs:
        ca, ra = a.call(m, p, body)
        cb, rb = b.call(m, p, body)
        errs: list[str] = []
        if ca != cb:
            errs.append(f"상태 코드 {ca} != {cb}: {str(rb)[:200]}")
        diff(ra, rb, "$", "", errs)
        if errs:
            bad += 1
            print(f"[다름] {m} {p} {json.dumps(body, ensure_ascii=False)[:120] if body else ''}")
            for e in errs[:12]:
                print(f"    {e}")
    print(f"요청 {len(reqs)}건 비교, 다른 응답 {bad}건")
    return 1 if bad else 0


if __name__ == "__main__":
    sys.exit(main())
