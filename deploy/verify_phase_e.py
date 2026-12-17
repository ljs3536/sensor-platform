"""Phase E 검증: 진동 ProtoNet(ADXL 3축 세트 · PIEZO 패킷) — 개발 Compose 스택 대상.

    cd deploy && python verify_phase_e.py          (pip: paho-mqtt, numpy)

확인 항목 (통합-설계-보완사항 Phase E 검증 기준)
1. 정상 진동(ADXL 세트·PIEZO 패킷) 모의 발행 → `/api/models/vib-samples` 표본 단위(세트/패킷) 확인
2. 학습 취소: 학습 시작 직후 취소 → canceled
3. 학습: ADXL·PIEZO 각각 ready, 전처리 스냅샷(g 환산 PSD 칸·fMax)과 축별 임계치(featureMeta) 저장
4. 수동 추론: 정상 < 1.0 ≤ 이상(배율), 축별 detail, 정지(유휴) 표본은 idle=true
5. 진동 모델 적용 → 이상 세트 발행 → 자동 추론(ai_infer vibration/auto) 기록, 정지 세트는 건너뜀
6. 연속 이상 → site_state.ai='over', state='ai_warn'(ISO SRSS 판정보다 낮은 순위)
7. 정리: 테스트 장치·패킷·모델 삭제
"""

from __future__ import annotations

import sys
import time
from urllib.parse import quote

import numpy as np

from _verify_common import ADMIN_PW, ADMIN_USER, Client, db_query, expect, ok, publish, step, wait_until

ADXL_MAC, PIEZO_MAC = "TESTEADXL001", "TESTEPIEZO01"
ADXL_FS, ADXL_N, ADXL_GLSB = 3200.0, 512, 1.0 / 256
PIEZO_FS, PIEZO_N, PIEZO_G_PER_LSB = 25600.0, 8192, (3.89 / 4096) / 0.1  # vmax/amax / (100 mV/g)
N_TRAIN = 30
rng = np.random.default_rng(7)
_tick = [int(time.time()) % 100000 * 10]
_adxl_low = [0]


def _hex(samples: np.ndarray) -> str:
    return np.clip(np.round(samples), -32768, 32767).astype(">i2").tobytes().hex().upper()


def _signal(fs: float, n: int, comps: list[tuple[float, float]], noise_g: float, g_per_lsb: float) -> np.ndarray:
    t = np.arange(n) / fs
    sig = np.zeros(n)
    for f, amp_g in comps:
        sig += amp_g * np.sin(2 * np.pi * f * t + rng.uniform(0, 2 * np.pi))
    sig += rng.normal(0, noise_g, n)
    return sig / g_per_lsb


def adxl_set(kind: str) -> list[tuple[str, dict]]:
    """ADXL X·Y·Z 1세트. normal: 120 Hz, abnormal: + 450 Hz 강한 성분(X축), idle: 잡음만."""
    out = []
    _tick[0] += 1
    base = _adxl_low[0]
    _adxl_low[0] = (base + 3) & 15
    for i, axis in enumerate(("X", "Y", "Z")):
        if kind == "idle":
            comps, noise = [], 0.0005
        else:
            comps = [(120.0, 0.06 if axis != "Z" else 0.03)]
            if kind == "abnormal" and axis == "X":
                comps.append((450.0, 0.12))
            noise = 0.004
        seq = f"{i + 1}{(base + i) & 15:X}"
        out.append((f"V/{ADXL_MAC}", {
            "dvicMacAddr": ADXL_MAC, "gwMacAddr": "GW0E", "seq": seq, "tick": str(_tick[0]),
            "samplerate": "0x0F", "numofsample": ADXL_N, "acqStatus": "OK",
            "sensorData": _hex(_signal(ADXL_FS, ADXL_N, comps, noise, ADXL_GLSB)),
        }))
    return out


def piezo_packet(kind: str) -> list[tuple[str, dict]]:
    """PIEZO 1패킷. normal: 120 Hz, abnormal: + 600 Hz 성분."""
    _tick[0] += 1
    comps = [(120.0, 0.25)]
    if kind == "abnormal":
        comps.append((600.0, 0.5))
    return [(f"V/{PIEZO_MAC}", {
        "dvicMacAddr": PIEZO_MAC, "gwMacAddr": "GW0E", "seq": f"0{_tick[0] & 15:X}", "tick": str(_tick[0]),
        "samplerate": str(int(PIEZO_FS)), "numofsample": PIEZO_N, "acqStatus": "OK",
        "sensorData": _hex(_signal(PIEZO_FS, PIEZO_N, comps, 0.02, PIEZO_G_PER_LSB)),
    })]


def publish_slow(packets: list[tuple[str, dict]], per_batch: int = 3) -> None:
    for i in range(0, len(packets), per_batch):
        publish(packets[i:i + per_batch])
        time.sleep(0.05)


def count(mac: str) -> int:
    return int(db_query(f"SELECT COUNT(*) FROM packet WHERE mac='{mac}'"))


def cleanup() -> None:
    macs = f"'{ADXL_MAC}','{PIEZO_MAC}'"
    for sql in (
        f"DELETE FROM device_active_model WHERE mac IN ({macs})",
        f"DELETE FROM ai_infer WHERE mac IN ({macs})",
        f"DELETE FROM ai_model_packet WHERE model_id IN (SELECT id FROM ai_model WHERE mac IN ({macs}))",
        f"DELETE FROM ai_model WHERE mac IN ({macs})",
        f"DELETE FROM site_state_history WHERE mac IN ({macs})",
        f"DELETE FROM site_state WHERE mac IN ({macs})",
        f"DELETE FROM packet WHERE mac IN ({macs})",
        f"DELETE FROM sensor_config WHERE mac IN ({macs})",
        f"DELETE FROM device WHERE mac IN ({macs})",
    ):
        db_query(sql)


def drop_models(admin: Client) -> None:
    """이전 실행이 남긴 테스트 모델은 API로 지워 sensor-ai 모델 파일까지 정리한다."""
    ids = db_query(f"SELECT id FROM ai_model WHERE mac IN ('{ADXL_MAC}','{PIEZO_MAC}') AND status <> 'training'")
    for mid in ids.split():
        admin.call("DELETE", f"/api/models/{mid}")


def wait_training(admin: Client, model_id: int, timeout_s: float = 300) -> dict:
    def done():
        st, body = admin.call("GET", f"/api/models/train/{model_id}")
        return body if st == 200 and body.get("status") != "training" else None
    return wait_until(f"모델 {model_id} 학습 종료", done, timeout_s, 2.0)


def train(admin: Client, mac: str, sensor_type: str, keys: list, name: str, epochs: int = 20) -> dict:
    body = {"mac": mac, "sensorType": sensor_type, "name": name,
            "params": {"epochs": epochs, "lr": 0.0005, "support": 5, "query": 8, "filters": 16}}
    body["setKeys" if sensor_type == "ADXL" else "packetIds"] = keys
    return expect(admin.call("POST", "/api/models/train", body), 202, what=f"{sensor_type} 학습 시작")


def infer(admin: Client, model_id: int, sensor_type: str, mac: str, key) -> dict:
    body = {"modelId": model_id, "mac": mac, "setKey": key} if sensor_type == "ADXL" else {"modelId": model_id, "packetId": key}
    return expect(admin.call("POST", "/api/models/infer", body), 200, what=f"{sensor_type} 수동 추론")


def sample_keys(admin: Client, mac: str, sensor_type: str) -> list:
    res = expect(admin.call("GET", f"/api/models/vib-samples?mac={mac}&sensorType={sensor_type}&start=2020-01-01&ids=1"), 200)
    return [k for k, _t in res["ids"]]


def main() -> int:
    admin = Client("admin")
    expect(admin.login(ADMIN_USER, ADMIN_PW), 200, what="관리자 로그인")
    drop_models(admin)
    cleanup()

    step("1. 정상 진동 모의 발행 · 표본 목록")
    publish_slow([p for _ in range(N_TRAIN) for p in adxl_set("normal")])
    publish_slow([p for _ in range(N_TRAIN) for p in piezo_packet("normal")], per_batch=2)
    wait_until("ADXL·PIEZO 적재", lambda: count(ADXL_MAC) == N_TRAIN * 3 and count(PIEZO_MAC) == N_TRAIN, 90)
    for mac, name in ((ADXL_MAC, "E-ADXL 펌프"), (PIEZO_MAC, "E-PIEZO 모터")):
        expect(admin.call("PATCH", f"/api/devices/{mac}", {"displayName": name}), 200, what="장치 이름")
    adxl_keys = sample_keys(admin, ADXL_MAC, "ADXL")
    piezo_ids = [int(k) for k in sample_keys(admin, PIEZO_MAC, "PIEZO")]
    assert len(adxl_keys) == N_TRAIN and all(k.startswith(f"ADXL|{ADXL_MAC}|") for k in adxl_keys), adxl_keys[:3]
    assert len(piezo_ids) == N_TRAIN
    page = expect(admin.call("GET", f"/api/models/vib-samples?mac={ADXL_MAC}&sensorType=ADXL&start=2020-01-01&size=5"), 200)
    r0 = page["rows"][0]
    assert r0["xId"] and r0["yId"] and r0["zId"] and r0["packetId"] == max(r0["xId"], r0["yId"], r0["zId"]), r0
    ok(f"ADXL {len(adxl_keys)}세트(X·Y·Z 묶음, 대표=마지막 축) · PIEZO {len(piezo_ids)}패킷")

    step("2. 학습 취소")
    started = train(admin, PIEZO_MAC, "PIEZO", piezo_ids, "E-취소용", epochs=500)
    mid = started["modelId"]
    time.sleep(1.0)
    expect(admin.call("POST", f"/api/models/train/{mid}/cancel"), 200, what="학습 취소")
    st = wait_training(admin, mid, 60)
    assert st["status"] == "canceled", st
    ok(f"모델 {mid} 학습 취소 → {st['status']}")

    step("3. 학습 (ADXL 3축 · PIEZO)")
    a = train(admin, ADXL_MAC, "ADXL", adxl_keys, "E-ADXL 정상")
    assert a["packetCount"] == N_TRAIN and a["excludedIdle"] == 0, a
    ok(f"ADXL 특징: 0~{a['fMaxHz']}Hz {a['bins']}칸")
    a_st = wait_training(admin, a["modelId"])
    assert a_st["status"] == "ready", a_st
    p = train(admin, PIEZO_MAC, "PIEZO", piezo_ids, "E-PIEZO 정상")
    ok(f"PIEZO 특징: 0~{p['fMaxHz']}Hz {p['bins']}칸")
    p_st = wait_training(admin, p["modelId"])
    assert p_st["status"] == "ready", p_st
    det = expect(admin.call("GET", f"/api/models/{a['modelId']}"), 200)
    thr = (det.get("featureMeta") or {}).get("channelThresholds") or {}
    assert det["sensorDomain"] == "vibration" and det["sensorType"] == "ADXL" and set(thr) == {"X", "Y", "Z"}, det
    assert det["preprocess"]["bins"] == a["bins"] and det["threshold"] == 1.0, det["preprocess"]
    ok(f"ADXL ready · 축 임계치 {thr} · 전처리 {det['preprocess']['summary']}")
    lst = expect(admin.call("GET", f"/api/models?mac={ADXL_MAC}&domain=vibration"), 200)
    assert [m["id"] for m in lst["items"] if m["status"] == "ready"] == [a["modelId"]], lst
    ultra_list = expect(admin.call("GET", f"/api/models?mac={ADXL_MAC}"), 200)
    assert all(m.get("sensorDomain", "ultrasonic") == "ultrasonic" for m in ultra_list["items"]), "초음파 목록에 진동 모델 섞임"
    ok("모델 목록 도메인 분리(초음파 기본 목록에 진동 모델 없음)")

    step("4. 수동 추론 (정상 < 1 ≤ 이상, 정지 표본)")
    publish_slow([p_ for _ in range(2) for p_ in adxl_set("abnormal")] + adxl_set("idle"))
    publish_slow([p_ for _ in range(2) for p_ in piezo_packet("abnormal")], per_batch=1)
    wait_until("이상·정지 표본 적재", lambda: count(ADXL_MAC) == (N_TRAIN + 3) * 3 and count(PIEZO_MAC) == N_TRAIN + 2, 60)
    keys_now = sample_keys(admin, ADXL_MAC, "ADXL")  # 최신순
    idle_key, abn_key, normal_key = keys_now[0], keys_now[1], keys_now[3]
    rn = infer(admin, a["modelId"], "ADXL", ADXL_MAC, normal_key)
    rb = infer(admin, a["modelId"], "ADXL", ADXL_MAC, abn_key)
    ri = infer(admin, a["modelId"], "ADXL", ADXL_MAC, idle_key)
    print(f"    ADXL 정상 {rn['score']:.3f} {rn['detail']}\n    ADXL 이상 {rb['score']:.3f} {rb['detail']}\n    정지 SRSS {ri['srssMms']:.3f} idle={ri['idle']}")
    assert rn["score"] < 1.0 <= rb["score"] and not rn["anomaly"] and rb["anomaly"], (rn["score"], rb["score"])
    chans = rb["detail"]["channels"]
    assert max(chans, key=lambda c: chans[c]["ratio"]) == "X", chans
    assert ri["idle"] and not rn["idle"], (ri, rn)
    ok(f"ADXL 정상 {rn['score']:.2f} < 1 ≤ 이상 {rb['score']:.2f}(최대 기여 X축) · 정지 표본 idle")
    normals = [infer(admin, a["modelId"], "ADXL", ADXL_MAC, k)["score"] for k in keys_now[3:]]
    fp = sum(1 for v in normals if v >= 1.0)
    assert fp <= len(normals) // 10, sorted(normals)[-5:]
    ok(f"정상 {len(normals)}세트 오탐 {fp}건(≤10%) · 배율 중앙값 {float(np.median(normals)):.2f}, 최대 {max(normals):.2f}")
    pz = sample_keys(admin, PIEZO_MAC, "PIEZO")
    pn = infer(admin, p["modelId"], "PIEZO", PIEZO_MAC, int(pz[-1]))
    pb = infer(admin, p["modelId"], "PIEZO", PIEZO_MAC, int(pz[0]))
    assert pn["score"] < 1.0 <= pb["score"], (pn["score"], pb["score"])
    ok(f"PIEZO 정상 {pn['score']:.2f} < 1 ≤ 이상 {pb['score']:.2f} (SRSS {pn['srssMms']:.2f} mm/s)")
    hist = expect(admin.call("GET", f"/api/models/vib-samples/history?mac={ADXL_MAC}&setKey={quote(abn_key, safe='')}"), 200)
    assert hist["rows"] and hist["rows"][0]["source"] == "manual" and hist["rows"][0]["detailJson"]["channels"], hist
    ok("표본별 추론 이력(detailJson) 조회")
    expect(admin.call("POST", "/api/models/infer", {"modelId": a["modelId"], "packetId": int(pz[0])}), 400, what="종류 불일치 추론")
    ok("ADXL 모델에 PIEZO 패킷 추론 → 400")

    step("5. 진동 모델 적용 → 자동 추론")
    expect(admin.call("PUT", f"/api/devices/{ADXL_MAC}/vib-model", {"sensorType": "PIEZO", "modelId": a["modelId"]}), 400, what="종류 다른 모델 적용")
    expect(admin.call("PUT", f"/api/devices/{ADXL_MAC}/active-model", {"autoInferEnabled": True, "activeModelId": a["modelId"]}), 400,
           what="초음파 적용에 진동 모델")
    expect(admin.call("PUT", f"/api/devices/{ADXL_MAC}/vib-model", {"sensorType": "ADXL", "modelId": a["modelId"], "autoInferEnabled": True}), 200)
    dev = expect(admin.call("GET", f"/api/devices/{ADXL_MAC}"), 200)
    assert (dev.get("vibModels") or {}).get("ADXL", {}).get("modelId") == a["modelId"], dev.get("vibModels")
    ok("ADXL 진동 모델 적용(종류 불일치·초음파 경로 거절)")
    publish_slow(adxl_set("idle") + [p_ for _ in range(3) for p_ in adxl_set("abnormal")])

    def auto_rows():
        out = db_query(f"SELECT COUNT(*), COALESCE(SUM(anomaly),0) FROM ai_infer WHERE mac='{ADXL_MAC}' AND source='auto' AND sensor_domain='vibration'")
        n, an = (int(x) for x in out.split("\t"))
        return (n, an) if n >= 3 else None
    n, an = wait_until("진동 자동 추론 3건", auto_rows, 60, 1.0)
    assert n == 3 and an == 3, (n, an)
    last = db_query(f"SELECT d.last_vib_infer_id = MAX(i.id) FROM device d JOIN ai_infer i ON i.mac=d.mac AND i.source='auto' WHERE d.mac='{ADXL_MAC}'")
    assert last == "1", last
    ok("이상 세트 3건 자동 추론(전부 이상) · 정지 세트 건너뜀 · device.last_vib_infer_id 갱신")

    step("6. 현장 이중 알람 (AI 이상)")
    def site_ai():
        out = db_query(f"SELECT state, ai FROM site_state WHERE mac='{ADXL_MAC}'")
        return out if out and out.split("\t")[1] == "over" else None
    row = wait_until("site_state.ai = over", site_ai, 150, 3.0)
    state = row.split("\t")[0]
    print(f"    site_state: {row}")
    assert state in ("ai_warn", "alarm", "lost", "warn"), row
    status = expect(admin.call("GET", "/api/site/status"), 200)
    s = next(x for x in status["sensors"] if x["mac"] == ADXL_MAC)
    assert s["aiState"] == "over" and s["vibAiAnomaly"] and s["vibAiDetail"]["channels"], s
    ok(f"site_state={state}, ai=over · /api/site/status vibAi* 노출")
    if state == "ai_warn":
        ev = db_query(f"SELECT state, ai FROM site_state_history WHERE mac='{ADXL_MAC}' ORDER BY id DESC LIMIT 1")
        assert ev.startswith("ai_warn"), ev
        ok(f"상태 이력 기록: {ev}")

    step("7. 정리")
    drop_models(admin)
    cleanup()
    ok("테스트 장치·패킷·모델 정리")
    print("\nPhase E 검증: ALL PASSED")
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except AssertionError as exc:
        print(f"\nFAILED: {exc}")
        sys.exit(1)
