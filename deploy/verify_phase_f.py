"""Phase F 통계 제외 검증 — 개발 Compose 스택 대상.

    cd deploy && python verify_phase_f.py          (pip: paho-mqtt, numpy)

확인 항목
1. 초음파 4패킷 · ADXL 3세트 발행 → 기준 통계(규칙 추가·삭제로 그 버킷만 계산)
2. 패킷 단건 제외 → 그 초음파 버킷만 다시 계산(packet_count −1, 다른 장치 통계는 그대로)
3. ADXL 세트 제외 → 진동 measurement set_count −1, 같은 대상 중복 등록 409, 패킷 조회 excluded
4. 진단모델 학습 목록: 기본은 제외 데이터 숨김, hideExcluded=0이면 보이고 excluded 표시
5. 센서 이동 초기화(POST /api/devices/{mac}/stats-reset · 기간 규칙 start 없음, end=이동 시각, relocated) → 그 시간 버킷의 모든 패킷이 빠져 통계 행 삭제, 장치 목록 규칙 수
6. 입력 검증(scope·시작≥끝·대상 없음 400)
7. 규칙 전부 삭제 → 통계가 기준값과 100% 같음, 원본 packet 변경 없음, 감사 로그
8. 정리
"""

from __future__ import annotations

import sys
import time
from datetime import datetime, timedelta

from _verify_common import ADMIN_PW, ADMIN_USER, Client, db_query, expect, make_ultra_hex, ok, publish, step, wait_until
from verify_phase_e import ADXL_GLSB, ADXL_N, ADXL_FS, _hex, _signal

ULTRA_MAC = "TESTFULTRA01"
ADXL_MAC = "TESTFADXL001"
MACS = (ULTRA_MAC, ADXL_MAC)
_tick = [int(time.time()) % 100000 * 10]
_low = [0]


def ultra_packet(i: int) -> tuple[str, dict]:
    _tick[0] += 1
    return (f"D/{ULTRA_MAC}", {
        "dvicMacAddr": ULTRA_MAC, "gwMacAddr": "GW0F", "seq": f"{_tick[0] & 0xFF:02X}", "tick": str(_tick[0]),
        # 마지막 패킷이 가장 큰 봉우리 → 그것을 빼면 peak_db_max가 바뀐다
        "sensorData": make_ultra_hex(0.4 + i * 0.02, 1.8 + i * 1.5),
    })


def adxl_set(amp_g: float) -> list[tuple[str, dict]]:
    _tick[0] += 1
    base = _low[0]
    _low[0] = (base + 3) & 15
    out = []
    for i, axis in enumerate(("X", "Y", "Z")):
        out.append((f"V/{ADXL_MAC}", {
            "dvicMacAddr": ADXL_MAC, "gwMacAddr": "GW0F", "seq": f"{i + 1}{(base + i) & 15:X}", "tick": str(_tick[0]),
            "samplerate": "0x0F", "numofsample": ADXL_N, "acqStatus": "OK",
            "sensorData": _hex(_signal(ADXL_FS, ADXL_N, [(120.0, amp_g)], 0.004, ADXL_GLSB)),
        }))
    return out


def cleanup() -> None:
    macs = ",".join(f"'{m}'" for m in MACS)
    for sql in (
        f"DELETE FROM stat_exclusion WHERE mac IN ({macs})",
        f"DELETE FROM stat_recompute WHERE mac IN ({macs})",
        f"DELETE FROM ultra_stat WHERE mac IN ({macs})",
        f"DELETE FROM measurement WHERE mac IN ({macs})",
        f"DELETE FROM site_state_history WHERE mac IN ({macs})",
        f"DELETE FROM site_state WHERE mac IN ({macs})",
        f"DELETE FROM ai_infer WHERE mac IN ({macs})",
        f"DELETE FROM packet WHERE mac IN ({macs})",
        f"DELETE FROM sensor_config WHERE mac IN ({macs})",
        f"DELETE FROM device WHERE mac IN ({macs})",
    ):
        db_query(sql)


ULTRA_COLS = ("DATE_FORMAT(hour, '%Y-%m-%d %H:00:00'), packet_count, overall_db, overall_db_max, peak_db, peak_db_max, peak_khz, band_low_db, band_mid_db, "
              "band_high_db, floor_db, prominence_db, peak_hist, first_at, last_at, first_id, through_id")
MEAS_COLS = ("sensor_type, DATE_FORMAT(hour, '%Y-%m-%d %H:00:00'), srss_mms, srss_mms_max, x_mms, y_mms, z_mms, srss, rms, peak, set_count, first_at, last_at, "
             "received_at, first_id, through_id, g_per_lsb, sample_rate, sample_count")


def ultra_rows() -> dict[str, list[str]]:
    out = db_query(f"SELECT {ULTRA_COLS} FROM ultra_stat WHERE mac='{ULTRA_MAC}' ORDER BY hour")
    return {line.split("\t")[0]: line.split("\t") for line in out.splitlines() if line}


def meas_rows(profile: int) -> dict[str, list[str]]:
    out = db_query(f"SELECT {MEAS_COLS} FROM measurement WHERE mac='{ADXL_MAC}' AND profile_id={profile} ORDER BY sensor_type, hour")
    return {"|".join(line.split("\t")[:2]): line.split("\t") for line in out.splitlines() if line}


def computed_at(table: str, mac: str) -> str:
    return db_query(f"SELECT GROUP_CONCAT(computed_at ORDER BY hour) FROM {table} WHERE mac='{mac}'")


def packet_digest() -> str:
    macs = ",".join(f"'{m}'" for m in MACS)
    return db_query(
        f"SELECT COUNT(*), SUM(CRC32(CONCAT_WS('|', id, mac, received_at, sensor_type, IFNULL(axis,''), IFNULL(set_key,''), "
        f"sensor_data_hex))) FROM packet WHERE mac IN ({macs})")


def wait_drained(admin: Client, what: str) -> None:
    def done() -> bool:
        pend = int(db_query(f"SELECT COUNT(*) FROM stat_recompute WHERE mac IN ('{ULTRA_MAC}','{ADXL_MAC}')"))
        return pend == 0
    wait_until(f"부분 재집계 완료({what})", done, timeout_s=60)


def add_rule(admin: Client, body: dict, status: int = 201, code: str | None = None) -> dict:
    res = admin.call("POST", "/api/stats/exclusions", body)
    return expect(res, status, code, f"규칙 등록 {body}")


def main() -> int:
    admin = Client("admin")
    expect(admin.login(ADMIN_USER, ADMIN_PW), 200, what="관리자 로그인")
    cleanup()

    step("1. 데이터 발행 · 기준 통계")
    for i in range(4):
        publish([ultra_packet(i)])
        time.sleep(0.05)
    for amp in (0.05, 0.08, 0.2):
        publish(adxl_set(amp))
        time.sleep(0.1)
    wait_until("초음파 4건 저장", lambda: int(db_query(f"SELECT COUNT(*) FROM packet WHERE mac='{ULTRA_MAC}'")) == 4)
    wait_until("ADXL 9건(3세트) 저장", lambda: int(db_query(
        f"SELECT COUNT(DISTINCT set_key) FROM packet WHERE mac='{ADXL_MAC}' AND set_key <> ''")) == 3
        and int(db_query(f"SELECT COUNT(*) FROM packet WHERE mac='{ADXL_MAC}'")) == 9)
    digest0 = packet_digest()
    ultra_ids = [int(x) for x in db_query(f"SELECT id FROM packet WHERE mac='{ULTRA_MAC}' ORDER BY id").split()]
    set_keys = db_query(f"SELECT DISTINCT set_key FROM packet WHERE mac='{ADXL_MAC}' ORDER BY set_key").split()
    adxl_pid = int(db_query(f"SELECT MIN(id) FROM packet WHERE mac='{ADXL_MAC}' AND set_key='{set_keys[-1]}'"))
    profile = int(expect(admin.call("GET", "/api/stats/status"), 200)["activeProfileId"])

    # 기준값: 규칙을 넣었다 바로 지우면 그 버킷이 대기열에 들어가 규칙 없는 상태로 계산된다(전체 재집계 불필요)
    r1 = add_rule(admin, {"scope": "packet", "packetId": ultra_ids[0], "reason": "other"})
    r2 = add_rule(admin, {"scope": "set", "mac": ADXL_MAC, "setKey": set_keys[0], "reason": "other"})
    expect(admin.call("DELETE", f"/api/stats/exclusions/{r1['id']}"), 200)
    expect(admin.call("DELETE", f"/api/stats/exclusions/{r2['id']}"), 200)
    wait_drained(admin, "기준")
    base_u = ultra_rows()
    base_m = meas_rows(profile)
    assert base_u and sum(int(r[1]) for r in base_u.values()) == 4, f"초음파 기준 통계: {base_u}"
    assert base_m and sum(int(r[10]) for r in base_m.values()) == 3, f"진동 기준 통계: {base_m}"
    ok(f"기준 통계 초음파 {len(base_u)}개 시간 · 4패킷, 진동 {len(base_m)}개 시간 · 3세트 (프로필 {profile})")

    step("2. 패킷 단건 제외 → 그 버킷만 다시 계산")
    meas_at = computed_at("measurement", ADXL_MAC)
    hit = add_rule(admin, {"scope": "packet", "packetId": ultra_ids[-1], "reason": "anomaly", "memo": "verify"})
    assert hit["targetPackets"] == 1 and hit["buckets"] >= 1, hit
    wait_drained(admin, "단건")
    u = ultra_rows()
    assert sum(int(r[1]) for r in u.values()) == 3, u
    hour_last = db_query(f"SELECT DATE_FORMAT(received_at,'%Y-%m-%d %H:00:00') FROM packet WHERE id={ultra_ids[-1]}")
    assert u[hour_last][5] != base_u[hour_last][5], "가장 큰 봉우리를 빼면 peak_db_max가 바뀌어야 함"
    for h, row in base_u.items():
        if h != hour_last:
            assert u[h] == row, f"다른 시간 버킷 변경됨: {h}"
    assert computed_at("measurement", ADXL_MAC) == meas_at, "다른 장치 통계가 다시 계산됨"
    ok(f"초음파 packet_count 4→3, peak_db_max {base_u[hour_last][5]} → {u[hour_last][5]}, 진동 통계는 그대로")

    step("3. ADXL 세트 제외")
    srule = add_rule(admin, {"scope": "set", "mac": ADXL_MAC, "setKey": set_keys[-1], "reason": "maintenance"})
    assert srule["targetPackets"] == 3, srule
    add_rule(admin, {"scope": "set", "mac": ADXL_MAC, "setKey": set_keys[-1]}, 409, "DUPLICATE_EXCLUSION")
    add_rule(admin, {"scope": "packet", "packetId": ultra_ids[-1]}, 409, "DUPLICATE_EXCLUSION")
    wait_drained(admin, "세트")
    m = meas_rows(profile)
    assert sum(int(r[10]) for r in m.values()) == 2, m
    st = expect(admin.call("GET", f"/api/stats/exclusions/packet/{adxl_pid}"), 200)
    assert st["excluded"] and st["items"][0]["scope"] == "set", st
    st2 = expect(admin.call("GET", f"/api/stats/exclusions/packet/{ultra_ids[0]}"), 200)
    assert not st2["excluded"], st2
    ok("set_count 3→2, 중복 등록 409, 패킷별 제외 상태 조회")

    step("4. 진단모델 학습 목록 숨김 필터")
    lst = expect(admin.call("GET", f"/api/models/packets?mac={ULTRA_MAC}&size=50"), 200)
    assert lst["total"] == 3 and all(int(r["excluded"]) == 0 for r in lst["rows"]), lst["total"]
    lst = expect(admin.call("GET", f"/api/models/packets?mac={ULTRA_MAC}&size=50&hideExcluded=0"), 200)
    flags = {r["id"]: int(r["excluded"]) for r in lst["rows"]}
    assert lst["total"] == 4 and flags[ultra_ids[-1]] == 1, flags
    ids = expect(admin.call("GET", f"/api/models/packets?mac={ULTRA_MAC}&ids=1"), 200)
    assert ultra_ids[-1] not in [x[0] for x in ids["ids"]], ids
    vs = expect(admin.call("GET", f"/api/models/vib-samples?mac={ADXL_MAC}&sensorType=ADXL&size=50"), 200)
    assert vs["total"] == 2 and set_keys[-1] not in [r["setKey"] for r in vs["rows"]], vs["total"]
    vs = expect(admin.call("GET", f"/api/models/vib-samples?mac={ADXL_MAC}&sensorType=ADXL&size=50&hideExcluded=0"), 200)
    vflags = {r["setKey"]: int(r["excluded"]) for r in vs["rows"]}
    assert vs["total"] == 3 and vflags[set_keys[-1]] == 1 and vflags[set_keys[0]] == 0, vflags
    ok("기본 숨김(초음파 3/4, ADXL 2/3), hideExcluded=0이면 전체 + excluded 표시, 일괄 선택 id에서도 빠짐")

    step("5. 센서 이동 초기화")
    move_at = (datetime.now() + timedelta(minutes=5)).strftime("%Y-%m-%dT%H:%M")
    rel_u = expect(admin.call("POST", f"/api/devices/{ULTRA_MAC}/stats-reset", {"endAt": move_at, "memo": "이동"}), 201, what="센서 이동 초기화")
    rel_a = add_rule(admin, {"scope": "range", "mac": ADXL_MAC, "endAt": move_at, "reason": "relocated"})
    assert rel_u["targetPackets"] == 4 and rel_a["targetPackets"] == 9, (rel_u, rel_a)
    wait_drained(admin, "이동 초기화")
    assert not ultra_rows(), f"초음파 통계 행이 남음: {ultra_rows()}"
    assert not meas_rows(profile), f"진동 통계 행이 남음: {meas_rows(profile)}"
    devs = expect(admin.call("GET", "/api/devices"), 200)["items"]
    d = next(x for x in devs if x["mac"] == ULTRA_MAC)
    assert d["exclusionCount"] == 2 and d["relocatedAt"], d
    lst = expect(admin.call("GET", f"/api/stats/exclusions?mac={ULTRA_MAC}"), 200)
    assert [r["scope"] for r in lst["items"]] == ["range", "packet"] and lst["items"][0]["reason"] == "relocated", lst
    ok("이동 시각 이전 데이터 전부 제외 → ultra_stat·measurement 행 삭제, 장치 목록 규칙 2건 · 이동 시각")

    step("6. 입력 검증")
    add_rule(admin, {"scope": "bogus", "mac": ULTRA_MAC, "endAt": move_at}, 400)
    add_rule(admin, {"scope": "range", "mac": ULTRA_MAC, "startAt": "2026-01-02T00:00", "endAt": "2026-01-01T00:00"}, 400)
    add_rule(admin, {"scope": "range", "mac": ULTRA_MAC}, 400)
    add_rule(admin, {"scope": "set", "mac": ULTRA_MAC, "setKey": "ADXL|NOPE|1"}, 400)
    add_rule(admin, {"scope": "range", "mac": ULTRA_MAC, "endAt": move_at, "reason": "why"}, 400)
    ok("잘못된 scope·reason, 시작≥끝, 기간 없음, 대상 없는 세트 → 400")

    step("7. 규칙 전부 삭제(복원) → 기준값과 동일")
    rules = expect(admin.call("GET", f"/api/stats/exclusions?mac={ULTRA_MAC}"), 200)["items"] + \
        expect(admin.call("GET", f"/api/stats/exclusions?mac={ADXL_MAC}"), 200)["items"]
    for r in rules:
        expect(admin.call("DELETE", f"/api/stats/exclusions/{r['id']}"), 200)
    expect(admin.call("DELETE", f"/api/stats/exclusions/{rules[0]['id']}"), 404)
    wait_drained(admin, "복원")
    assert ultra_rows() == base_u, f"초음파 복원 불일치\n{ultra_rows()}\n{base_u}"
    assert meas_rows(profile) == base_m, f"진동 복원 불일치\n{meas_rows(profile)}\n{base_m}"
    assert packet_digest() == digest0, "원본 packet이 바뀜"
    assert int(db_query(f"SELECT COUNT(*) FROM stat_exclusion WHERE mac IN ('{ULTRA_MAC}','{ADXL_MAC}')")) == 0
    st = expect(admin.call("GET", "/api/stats/status"), 200)
    assert "recomputePending" in st, st
    adds = int(db_query(f"SELECT COUNT(*) FROM audit_log WHERE action='STAT_EXCLUSION_ADD' AND target_mac IN ('{ULTRA_MAC}','{ADXL_MAC}')"))
    dels = int(db_query(f"SELECT COUNT(*) FROM audit_log WHERE action='STAT_EXCLUSION_DELETE' AND target_mac IN ('{ULTRA_MAC}','{ADXL_MAC}')"))
    assert adds >= 6 and dels >= 6, (adds, dels)
    ok(f"모든 통계 열이 기준값과 동일, packet {digest0.split()[0]}건 해시 불변, 감사 로그 등록 {adds} · 삭제 {dels}")

    step("8. 정리")
    cleanup()
    ok("테스트 데이터 정리")
    print("\nALL PASSED")
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except AssertionError as exc:
        print(f"\nFAILED: {exc}")
        cleanup()
        sys.exit(1)
