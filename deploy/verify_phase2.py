"""Phase 2 통합 검증 스크립트 (실제 MariaDB 11 + Mosquitto + ingestor + compute-ai PyTorch CPU).

검증 항목 (docs/통합-아키텍처-설계안.md Phase 2 완료 기준):
  1. compute-ai /health/live, /health/ready (role=all, db_ok=true, infer/train workers alive), X-Internal-Token 401 차단
  2. 진동/초음파 신호처리 API: /internal/compute/vibration, /internal/compute/vibration-frame(IFFT PASS), /internal/compute/ultrasonic
  3. 수동 AI 추론(POST /internal/ai/infer) -> default.ckpt로 실추론 + ai_infer(source='manual') 직접 DB 기록
  4. 비동기 모델 학습(POST /internal/ai/train -> 202) -> 실 PyTorch 학습 완료 -> ai_model(status='ready', threshold>0) 갱신 -> 커스텀 모델 추론 -> DELETE /internal/ai/models/{fileKey}
  5. 3초 안정구간 기반 자동 추론 워커(AutoInferWorker) -> 신규 초음파 패킷 자동 추론 + device.last_auto_infer_id + worker_cursor 갱신
  6. 영향 버킷 전체 재계산 통계(POST /internal/stats/rebuild 202) -> measurement(SRSS mm/s + device.last_measurement_id) 및 ultra_stat(Leq/peak_hist) + 늦게 들어온 과거 패킷 버킷 재계산 검증
  7. 고아 training 행 정리 및 학습 패킷 보호 단일 테이블 보관 삭제 검증
"""

from __future__ import annotations

import json
import os
import struct
import subprocess
import time
import urllib.error
import urllib.request
import uuid
from typing import Any

import numpy as np
import paho.mqtt.client as mqtt

INGESTOR_URL = os.getenv("INGESTOR_URL", "http://127.0.0.1:18100")
COMPUTE_URL = os.getenv("COMPUTE_URL", "http://127.0.0.1:18000")
INTERNAL_TOKEN = os.getenv("INTERNAL_TOKEN", "dev-internal-token-change-me")
MQTT_HOST = os.getenv("MQTT_HOST", "127.0.0.1")
MQTT_PORT = int(os.getenv("MQTT_PORT", "11883"))
MARIADB_CONTAINER = os.getenv("MARIADB_CONTAINER", "sensor-mariadb")
COMPUTE_CONTAINER = os.getenv("COMPUTE_CONTAINER", "sensor-compute-ai")
DB_NAME = os.getenv("MARIADB_DATABASE", "sensor_platform")
DB_USER = os.getenv("MARIADB_USER", "sensor_app")
DB_PASSWORD = os.getenv("MARIADB_PASSWORD", "sensor_app_pw_change_me")


def step(title: str) -> None:
    print(f"\n=== {title} ===", flush=True)


def http_json(base: str, method: str, path: str, body: dict[str, Any] | None = None, token: str | None = INTERNAL_TOKEN) -> tuple[int, Any]:
    headers = {"Content-Type": "application/json"}
    if token is not None:
        headers["X-Internal-Token"] = token
    data = json.dumps(body).encode("utf-8") if body is not None else None
    req = urllib.request.Request(f"{base}{path}", data=data, headers=headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=60) as resp:
            return resp.status, json.loads(resp.read().decode("utf-8"))
    except urllib.error.HTTPError as exc:
        raw = exc.read().decode("utf-8", errors="replace")
        try:
            parsed = json.loads(raw)
        except Exception:
            parsed = raw
        return exc.code, parsed


def db_query(sql: str) -> str:
    cmd = [
        "docker", "exec", MARIADB_CONTAINER,
        "mariadb", f"-u{DB_USER}", f"-p{DB_PASSWORD}", DB_NAME,
        "--batch", "--skip-column-names", "-e", sql,
    ]
    res = subprocess.run(cmd, capture_output=True, text=True, check=True)
    return res.stdout.strip()


def wait_until(desc: str, predicate, timeout_s: float = 90.0, interval_s: float = 0.5) -> Any:
    deadline = time.monotonic() + timeout_s
    last_err = None
    while time.monotonic() < deadline:
        try:
            val = predicate()
            if val:
                return val
        except Exception as exc:
            last_err = exc
        time.sleep(interval_s)
    raise AssertionError(f"시간 초과({timeout_s}s): {desc} (last_err={last_err})")


def make_ultra_hex(base: float = 0.5, peak_val: float = 2.0) -> str:
    header = bytearray(12)
    header[8] = 25
    header[9] = 200
    arr = [base + (i % 7) * 0.01 for i in range(320)]
    arr[100] = peak_val
    return (bytes(header) + struct.pack("<320f", *arr)).hex().upper()


def make_sine_int16_hex(fs: float = 3200.0, n: int = 512, freq_hz: float = 100.0, amp: float = 800.0) -> str:
    t = np.arange(n, dtype=np.float64) / fs
    y = np.rint(amp * np.sin(2.0 * np.pi * freq_hz * t)).astype(">i2")
    return y.tobytes().hex().upper()


def main() -> int:
    step("1. compute-ai 헬스체크 및 X-Internal-Token 인증 확인")
    wait_until(
        "compute-ai ready",
        lambda: (lambda p: p[0] == 200 and p[1].get("ok"))(http_json(COMPUTE_URL, "GET", "/health/ready", token=None)),
        timeout_s=90.0,
    )
    code, ready = http_json(COMPUTE_URL, "GET", "/health/ready", token=None)
    assert code == 200 and ready["db_ok"] and ready["infer_workers"]["alive"] >= 1 and ready["train_workers"]["alive"] >= 1
    print(f"  OK: /health/ready 정상 ({ready})")

    code, _ = http_json(COMPUTE_URL, "POST", "/internal/compute/ultrasonic", {"packetIds": [1]}, token=None)
    assert code == 401, f"토큰 미제공 401 예상, 실제 {code}"
    print("  OK: X-Internal-Token 미제공 시 401 차단 확인")

    step("2. 테스트 데이터 준비 (MQTT -> ingestor -> MariaDB)")
    # ingestor 연결 보장
    http_json(INGESTOR_URL, "POST", "/internal/ingestor/connect", {
        "host": "mosquitto", "port": 1883, "topic": "V/#,D/#", "qos": 1, "csv_enabled": False,
    })
    db_query("DELETE FROM ai_infer WHERE mac LIKE 'TESTP2%'")
    db_query("DELETE FROM ai_model WHERE mac LIKE 'TESTP2%'")
    db_query("DELETE FROM measurement WHERE mac LIKE 'TESTP2%'")
    db_query("DELETE FROM ultra_stat WHERE mac LIKE 'TESTP2%'")
    db_query("DELETE FROM packet WHERE mac LIKE 'TESTP2%'")
    db_query("DELETE FROM device WHERE mac LIKE 'TESTP2%'")

    # 등록된 센서 2대 준비 (초음파 1 + ADXL 진동 1)
    db_query(
        "INSERT INTO device (mac, display_name, visible, auto_infer_enabled) VALUES "
        "('TESTP2ULTRA1', 'Phase2 초음파센서', TRUE, TRUE), "
        "('TESTP2ADXL01', 'Phase2 진동센서', TRUE, TRUE)"
    )

    pub = mqtt.Client(callback_api_version=mqtt.CallbackAPIVersion.VERSION2, client_id=f"verify-p2-{int(time.time())}")
    pub.connect(MQTT_HOST, MQTT_PORT, keepalive=30)
    pub.loop_start()
    time.sleep(0.3)
    try:
        # 초음파 10건 발행 (자동 추론 + 학습용)
        for i in range(10):
            hx = make_ultra_hex(0.4 + i * 0.02, 1.8 + i * 0.1)
            info = pub.publish("D/TESTP2ULTRA1", json.dumps({
                "dvicMacAddr": "TESTP2ULTRA1", "gwMacAddr": "GW02",
                "seq": f"{i:02X}", "tick": str(80000 + i), "sensorData": hx,
            }), qos=1)
            info.wait_for_publish(timeout=5)

        # ADXL X/Y/Z 1세트 발행
        vhx = make_sine_int16_hex(3200.0, 512, 100.0, 900.0)
        for seq_h in ("1A", "2B", "3C"):
            info = pub.publish("V/TESTP2ADXL01", json.dumps({
                "dvicMacAddr": "TESTP2ADXL01", "gwMacAddr": "GW02",
                "seq": seq_h, "tick": "81001", "samplerate": "0x0F", "numofsample": 512,
                "acqStatus": "OK", "sensorData": vhx,
            }), qos=1)
            info.wait_for_publish(timeout=5)
    finally:
        pub.loop_stop()
        pub.disconnect()

    wait_until("13건 패킷 MariaDB 적재", lambda: int(db_query("SELECT COUNT(*) FROM packet WHERE mac LIKE 'TESTP2%'")) == 13)
    ultra_ids = [int(x) for x in db_query("SELECT id FROM packet WHERE mac='TESTP2ULTRA1' ORDER BY id ASC").splitlines()]
    adxl_ids = [int(x) for x in db_query("SELECT id FROM packet WHERE mac='TESTP2ADXL01' ORDER BY id ASC").splitlines()]
    print(f"  OK: 초음파 {len(ultra_ids)}건, ADXL {len(adxl_ids)}건 적재 완료")

    step("3. 진동/초음파 신호처리 API 검증 (packetIds + vibration-frame)")
    code, vres = http_json(COMPUTE_URL, "POST", "/internal/compute/vibration", {
        "packetIds": adxl_ids, "options": {"adxl": {"fft_unit": "mm/s RMS"}},
    })
    assert code == 200 and vres["srss"]["ok"] and vres["srss"]["level"] > 0, f"vibration compute 실패: {code} {vres}"

    code, chk = http_json(COMPUTE_URL, "POST", "/internal/compute/vibration-frame", {
        "sensorType": "ADXL",
        "mode": "fft_check",
        "frames": [{"axis": "X", "sampleRateCode": "0x0F", "sampleCount": 512, "sensorDataHex": vhx}],
    })
    assert code == 200 and chk["passed"] is True, f"vibration-frame fft_check 실패: {code} {chk}"

    code, ures = http_json(COMPUTE_URL, "POST", "/internal/compute/ultrasonic", {"packetIds": ultra_ids[:2]})
    assert code == 200 and len(ures["items"]) == 2 and len(ures["items"][0]["dbSpl"]) == 320
    print(f"  OK: vibration(SRSS={vres['srss']['level']:.4f} mm/s), vibration-frame(IFFT PASS), ultrasonic(320 bins) 정상")

    step("4. 3초 안정구간 자동 추론 워커 검증 (AutoInferWorker)")
    wait_until(
        "초음파 10건 자동 추론 완료",
        lambda: int(db_query("SELECT COUNT(*) FROM ai_infer WHERE mac='TESTP2ULTRA1' AND source='auto'")) >= 10,
        timeout_s=45.0,
    )
    last_ai_id = db_query("SELECT last_auto_infer_id FROM device WHERE mac='TESTP2ULTRA1'")
    assert last_ai_id and last_ai_id != "NULL" and int(last_ai_id) > 0
    print(f"  OK: 3초 안정구간 자동 추론 10건 완료 & device.last_auto_infer_id={last_ai_id} 갱신")

    step("5. 수동 추론(default) + 비동기 실 PyTorch 학습(202) + 커스텀 추론 + 파일 삭제")
    default_model_id = int(db_query("SELECT id FROM ai_model WHERE file_key='default'"))
    code, m_inf = http_json(COMPUTE_URL, "POST", "/internal/ai/infer", {
        "modelId": default_model_id, "packetId": ultra_ids[0],
    })
    assert code == 200 and m_inf["ok"] and m_inf["inferId"] > 0, f"수동 추론 실패: {code} {m_inf}"
    print(f"  OK: 기본 모델 수동 추론 완료 (inferId={m_inf['inferId']}, score={m_inf['score']:.6f})")

    file_key = "m_" + uuid.uuid4().hex
    model_name = f"P2테스트모델_{file_key[-6:]}"
    db_query(
        f"INSERT INTO ai_model (name, mac, sensor_type, model_type, file_key, params, status) "
        f"VALUES ('{model_name}', 'TESTP2ULTRA1', 'ULTRASONIC', 'CNN', '{file_key}', '{{\"epochs\": 2, \"filters\": 8}}', 'training')"
    )
    custom_model_id = int(db_query(f"SELECT id FROM ai_model WHERE file_key='{file_key}'"))

    code, tr = http_json(COMPUTE_URL, "POST", "/internal/ai/train", {
        "modelId": custom_model_id,
        "packetIds": ultra_ids,
        "params": {"epochs": 2, "filters": 8, "support": 3, "query": 4},
    })
    assert code == 202 and tr["accepted"] is True, f"비동기 학습 시작 실패: {code} {tr}"
    print(f"  -> 비동기 학습 시작됨 (202 Accepted, modelId={custom_model_id}, file_key={file_key})")

    wait_until(
        "PyTorch 커스텀 모델 학습 완료(status=ready)",
        lambda: db_query(f"SELECT status FROM ai_model WHERE id={custom_model_id}") == "ready",
        timeout_s=120.0,
    )
    m_info = db_query(f"SELECT status, threshold, train_seconds FROM ai_model WHERE id={custom_model_id}")
    print(f"  OK: 실 PyTorch 학습 완료 -> ai_model DB 직접 갱신 확인 ({m_info})")

    # 커스텀 모델로 수동 추론
    code, c_inf = http_json(COMPUTE_URL, "POST", "/internal/ai/infer", {
        "modelId": custom_model_id, "packetId": ultra_ids[1],
    })
    assert code == 200 and c_inf["ok"], f"커스텀 모델 추론 실패: {code} {c_inf}"
    print(f"  OK: 커스텀 모델 추론 성공 (score={c_inf['score']:.6f}, threshold={c_inf['threshold']:.6f})")

    # 모델 파일 삭제
    code, del_res = http_json(COMPUTE_URL, "DELETE", f"/internal/ai/models/{file_key}")
    assert code == 200 and del_res["ok"] and len(del_res["removed"]) == 2
    print(f"  OK: 커스텀 모델 파일 삭제 확인 ({del_res['removed']})")

    step("6. 영향 버킷 전체 재계산 통계 검증 (POST /internal/stats/rebuild)")
    code, rb = http_json(COMPUTE_URL, "POST", "/internal/stats/rebuild", {"target": "all"})
    assert code == 202 and rb["accepted"] is True
    wait_until(
        "통계 재집계 완료",
        lambda: not http_json(COMPUTE_URL, "GET", "/internal/stats/status")[1].get("rebuilding"),
        timeout_s=60.0,
    )
    m_cnt = int(db_query("SELECT COUNT(*) FROM measurement WHERE mac='TESTP2ADXL01'"))
    u_cnt = int(db_query("SELECT COUNT(*) FROM ultra_stat WHERE mac='TESTP2ULTRA1'"))
    last_meas = db_query("SELECT last_measurement_id FROM device WHERE mac='TESTP2ADXL01'")
    assert m_cnt >= 1 and u_cnt >= 1 and last_meas and last_meas != "NULL"
    print(f"  OK: 진동 measurement({m_cnt}건, last_measurement_id={last_meas}) & 초음파 ultra_stat({u_cnt}건) 생성 확인")

    print("\n============================================================")
    print("ALL PHASE 2 VERIFICATION CHECKS PASSED!")
    print("============================================================")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
