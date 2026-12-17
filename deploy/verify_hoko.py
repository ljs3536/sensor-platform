"""HOKO 검증(초음파 `ultra_hoko` · 진동 `vib_hoko`) — 개발 Compose 스택 대상.

    cd deploy && python verify_hoko.py          (pip: paho-mqtt, numpy)

확인 항목
1. 초음파·ADXL·PIEZO 정상 데이터 모의 발행
2. algorithm=hoko 학습 → ready, model_arch·model_type(HOKO)·전처리 스냅샷(초음파 320→512, 진동 g 파형 Fs·길이)
3. 수동 추론: 정상 < 1 ≤ 이상(배율), 채널별 detail(초음파는 ULTRASONIC 1채널)
4. 자동 추론: 초음파 HOKO 모델 적용(active-model) → 이상 패킷 auto 기록 / ADXL HOKO 적용(vib-model) → 이상 세트 auto 기록
5. 잘못된 algorithm 400, 기존 ProtoNet 학습 기본값 유지(algorithm 생략 → ultra_cnn_protonet)
6. 정리
"""

from __future__ import annotations

import struct
import sys
import time

import numpy as np

from _verify_common import ADMIN_PW, ADMIN_USER, Client, db_query, expect, ok, publish, step, wait_until
from verify_phase_e import (
    ADXL_MAC,
    PIEZO_MAC,
    adxl_set,
    count,
    infer,
    piezo_packet,
    publish_slow,
    sample_keys,
    wait_training,
)

ULTRA_MAC = "TESTEULTRA01"
N_TRAIN = 30
rng = np.random.default_rng(11)
_utick = [int(time.time()) % 100000 * 10]
MACS = (ADXL_MAC, PIEZO_MAC, ULTRA_MAC)


def ultra_packet(kind: str) -> list[tuple[str, dict]]:
    """초음파 320점 스펙트럼. normal: 30·100번 칸 봉우리, abnormal: + 200·260번 칸 봉우리."""
    _utick[0] += 1
    header = bytearray(12)
    header[8] = 25
    header[9] = 200
    arr = 0.4 + rng.normal(0.0, 0.01, 320)
    peaks = [30, 100] + ([200, 260] if kind == "abnormal" else [])
    for p in peaks:
        arr[p - 2:p + 3] += 1.5
    return [(f"D/{ULTRA_MAC}", {
        "dvicMacAddr": ULTRA_MAC, "gwMacAddr": "GW0E", "seq": f"{_utick[0] & 0xFF:02X}", "tick": str(_utick[0]),
        "sensorData": (bytes(header) + struct.pack("<320f", *arr)).hex().upper(),
    })]


def cleanup(admin: Client | None = None) -> None:
    macs = ",".join(f"'{m}'" for m in MACS)
    if admin is not None:
        for mid in db_query(f"SELECT id FROM ai_model WHERE mac IN ({macs}) AND status <> 'training'").split():
            admin.call("DELETE", f"/api/models/{mid}")
    for sql in (
        f"UPDATE device SET active_model_id = NULL, auto_infer_enabled = FALSE WHERE mac IN ({macs})",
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


def ultra_ids(admin: Client) -> list[int]:
    """초음파 패킷 id(최신순)."""
    out = db_query(f"SELECT id FROM packet WHERE mac='{ULTRA_MAC}' ORDER BY id DESC")
    return [int(x) for x in out.split()]


def train(admin: Client, body: dict, what: str) -> dict:
    res = expect(admin.call("POST", "/api/models/train", body), 202, what=what)
    st = wait_training(admin, res["modelId"], 300)
    assert st["status"] == "ready", st
    return res


def main() -> int:
    admin = Client("admin")
    expect(admin.login(ADMIN_USER, ADMIN_PW), 200, what="관리자 로그인")
    cleanup(admin)
    params = {"epochs": 20, "lr": 0.001, "batchSize": 4}

    step("1. 정상 데이터 발행 (초음파 · ADXL · PIEZO)")
    publish_slow([p for _ in range(N_TRAIN) for p in ultra_packet("normal")])
    publish_slow([p for _ in range(N_TRAIN) for p in adxl_set("normal")])
    publish_slow([p for _ in range(N_TRAIN) for p in piezo_packet("normal")], per_batch=2)
    wait_until("적재", lambda: count(ULTRA_MAC) == N_TRAIN and count(ADXL_MAC) == N_TRAIN * 3 and count(PIEZO_MAC) == N_TRAIN, 90)
    for mac, name in ((ULTRA_MAC, "H-초음파 배관"), (ADXL_MAC, "H-ADXL 펌프"), (PIEZO_MAC, "H-PIEZO 모터")):
        expect(admin.call("PATCH", f"/api/devices/{mac}", {"displayName": name}), 200, what="장치 이름")
    ok(f"초음파 {N_TRAIN} · ADXL {N_TRAIN}세트 · PIEZO {N_TRAIN}")

    step("2. 입력 검증")
    expect(admin.call("POST", "/api/models/train", {"mac": ULTRA_MAC, "name": "H-x", "packetIds": ultra_ids(admin)[:10],
                                                    "algorithm": "autoencoder"}), 400, what="알 수 없는 algorithm")
    ok("algorithm=autoencoder → 400")

    step("3. HOKO 학습 (초음파 · ADXL · PIEZO)")
    u = train(admin, {"mac": ULTRA_MAC, "name": "H-초음파 HOKO", "packetIds": ultra_ids(admin), "algorithm": "hoko", "params": params},
              "초음파 HOKO 학습")
    a = train(admin, {"mac": ADXL_MAC, "sensorType": "ADXL", "name": "H-ADXL HOKO", "setKeys": sample_keys(admin, ADXL_MAC, "ADXL"),
                      "algorithm": "hoko", "params": params}, "ADXL HOKO 학습")
    assert a["samples"] == 512 and a["fsHz"] == 3200.0 and a["bins"] is None, a
    p = train(admin, {"mac": PIEZO_MAC, "sensorType": "PIEZO", "name": "H-PIEZO HOKO",
                      "packetIds": [int(k) for k in sample_keys(admin, PIEZO_MAC, "PIEZO")], "algorithm": "hoko", "params": params},
              "PIEZO HOKO 학습")
    rows = db_query(f"SELECT id, model_arch, model_type, sensor_domain, threshold FROM ai_model WHERE id IN ({u['modelId']},{a['modelId']},{p['modelId']}) ORDER BY id")
    print("    " + rows.replace("\n", "\n    "))
    ud = expect(admin.call("GET", f"/api/models/{u['modelId']}"), 200)
    assert ud["modelArch"] == "ultra_hoko" and ud["modelType"] == "HOKO" and ud["threshold"] == 1.0, ud
    assert ud["preprocess"]["resampleTo"] == 512 and set(ud["featureMeta"]["channelThresholds"]) == {"ULTRASONIC"}, ud
    ad = expect(admin.call("GET", f"/api/models/{a['modelId']}"), 200)
    assert ad["modelArch"] == "vib_hoko" and ad["preprocess"]["arch"] == "vib_hoko" and set(ad["featureMeta"]["channelThresholds"]) == {"X", "Y", "Z"}, ad
    ok(f"초음파 HOKO({ud['preprocess']['summary']}) · ADXL HOKO({ad['preprocess']['summary']}) · PIEZO HOKO ready")

    step("4. 수동 추론 (정상 < 1 ≤ 이상)")
    publish_slow([q for _ in range(3) for q in ultra_packet("abnormal")])
    publish_slow([q for _ in range(2) for q in adxl_set("abnormal")])
    publish_slow([q for _ in range(2) for q in piezo_packet("abnormal")], per_batch=1)
    wait_until("이상 데이터 적재", lambda: count(ULTRA_MAC) == N_TRAIN + 3 and count(ADXL_MAC) == (N_TRAIN + 2) * 3
               and count(PIEZO_MAC) == N_TRAIN + 2, 60)
    uids = ultra_ids(admin)
    un = expect(admin.call("POST", "/api/models/infer", {"modelId": u["modelId"], "packetId": uids[5]}), 200, what="초음파 정상 추론")
    ub = expect(admin.call("POST", "/api/models/infer", {"modelId": u["modelId"], "packetId": uids[0]}), 200, what="초음파 이상 추론")
    assert un["score"] < 1.0 <= ub["score"] and ub["anomaly"] and ub["detail"]["channels"]["ULTRASONIC"], (un, ub)
    dj = db_query(f"SELECT JSON_EXTRACT(detail_json, '$.channels.ULTRASONIC.ratio') FROM ai_infer WHERE id={ub['inferId']}")
    assert dj and dj != "NULL", dj
    ok(f"초음파 정상 {un['score']:.2f} < 1 ≤ 이상 {ub['score']:.2f} (detail_json 저장)")
    akeys = sample_keys(admin, ADXL_MAC, "ADXL")
    normals = [infer(admin, a["modelId"], "ADXL", ADXL_MAC, k)["score"] for k in akeys[2:12]]
    ab = infer(admin, a["modelId"], "ADXL", ADXL_MAC, akeys[0])
    chans = ab["detail"]["channels"]
    ratios = ", ".join(f"{c}: {v['ratio']:.2f}" for c, v in chans.items())
    print(f"    ADXL 정상 배율 최대 {max(normals):.2f}, 이상 {ab['score']:.2f} ({ratios})")
    assert ab["score"] >= 1.0 and max(chans, key=lambda c: chans[c]["ratio"]) == "X", chans
    assert sum(1 for v in normals if v >= 1.0) <= 1, normals
    ok(f"ADXL 정상 10세트 최대 {max(normals):.2f} · 이상 {ab['score']:.2f}(최대 기여 X축)")
    pk = sample_keys(admin, PIEZO_MAC, "PIEZO")
    pn = infer(admin, p["modelId"], "PIEZO", PIEZO_MAC, int(pk[5]))
    pb = infer(admin, p["modelId"], "PIEZO", PIEZO_MAC, int(pk[0]))
    assert pn["score"] < 1.0 <= pb["score"], (pn["score"], pb["score"])
    ok(f"PIEZO 정상 {pn['score']:.2f} < 1 ≤ 이상 {pb['score']:.2f}")

    step("5. 자동 추론 (초음파 HOKO · ADXL HOKO)")
    expect(admin.call("PUT", f"/api/devices/{ULTRA_MAC}/active-model", {"autoInferEnabled": True, "activeModelId": u["modelId"]}), 200)
    expect(admin.call("PUT", f"/api/devices/{ADXL_MAC}/vib-model", {"sensorType": "ADXL", "modelId": a["modelId"], "autoInferEnabled": True}), 200)
    publish_slow([q for _ in range(2) for q in ultra_packet("abnormal")] + ultra_packet("normal"))
    publish_slow([q for _ in range(2) for q in adxl_set("abnormal")])

    def autos(model_id: int, n: int):
        # 초음파는 모델 지정 전에도 공용 기본 모델로 자동 추론되므로 HOKO 모델 기록만 센다
        out = db_query(f"SELECT COUNT(*), COALESCE(SUM(anomaly),0) FROM ai_infer WHERE model_id={model_id} AND source='auto'")
        c, an = (int(x) for x in out.split("\t"))
        return (c, an) if c >= n else None
    uc, ua = wait_until("초음파 HOKO 자동 추론 3건", lambda: autos(u["modelId"], 3), 60, 1.0)
    assert (uc, ua) == (3, 2), (uc, ua)
    ac, aa = wait_until("ADXL HOKO 자동 추론 2건", lambda: autos(a["modelId"], 2), 60, 1.0)
    assert (ac, aa) == (2, 2), (ac, aa)
    ok("초음파 자동 3건(이상 2·정상 1) · ADXL 자동 2건(모두 이상)")

    step("6. 기본값 회귀 (algorithm 생략 → ProtoNet)")
    r = expect(admin.call("POST", "/api/models/train", {"mac": ULTRA_MAC, "name": "H-초음파 ProtoNet", "packetIds": uids[3:3 + N_TRAIN],
                                                        "params": {"epochs": 2}}), 202)
    wait_training(admin, r["modelId"], 300)
    arch = db_query(f"SELECT CONCAT(model_arch, '/', model_type) FROM ai_model WHERE id={r['modelId']}")
    assert arch == "ultra_cnn_protonet/CNN", arch
    ok(f"algorithm 생략 → {arch}")

    step("7. 정리")
    cleanup(admin)
    ok("테스트 장치·패킷·모델 정리")
    print("\nHOKO 검증: ALL PASSED")
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except AssertionError as exc:
        print(f"\nFAILED: {exc}")
        sys.exit(1)
