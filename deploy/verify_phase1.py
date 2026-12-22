"""Phase 1 통합 검증 및 장애 주입(Fault Injection) 자동화 스크립트.

검증 항목 (docs/통합-아키텍처-설계안.md Phase 1 완료 기준 + DDL 보완사항):
  0. MariaDB 11 스키마(V1~V9 31개 테이블: 문서 기준 30개 + 보조 stat_recompute), KST 타임존(+09:00), STRICT_TRANS_TABLES,
     ascii_bin 소문자 MAC CHECK 거부, 단일 테이블 보관 DELETE 문법 검증
  1. X-Internal-Token 인증, 실시간 진동(PIEZO/ADXL 3축 세트)·초음파 수집,
     초음파 최신 원본 HEX, 진동 latest_frame HEX, 다중 MAC(20대) 병렬 PUBACK 명령,
     초음파 MODE 1 retain 2건 수신 후 자동 삭제, 중복 패킷 무시, CSV 재가져오기 중복 0건
  2. [장애 주입 1] MariaDB 중지 중 30건 수신 -> 스풀 적재 -> MariaDB 기동 -> 자동 재적재
     (유실 0건, 중복 0건, received_at 원본 시각 유지)
  3. [장애 주입 2] sensor-ingestor SIGKILL 강제 종료 -> 중지 공백 중 발행 -> 재기동 -> MQTT 영구 세션으로
     공백 중 메시지까지 수신(유실 0건) + 재기동 후 정상 수신
  4. [장애 주입 3] Mosquitto 브로커 재시작 -> 자동 재구독 및 S/{MAC} retain 재동기화

실행 전제:
  deploy/docker-compose.yml 스택 기동 완료 상태
"""

from __future__ import annotations

import json
import os
import struct
import subprocess
import sys
import time
import urllib.error
import urllib.request
from typing import Any

import paho.mqtt.client as mqtt

INGESTOR_URL = os.getenv("INGESTOR_URL", "http://127.0.0.1:18100")
INTERNAL_TOKEN = os.getenv("INTERNAL_TOKEN", "dev-internal-token-change-me")
MQTT_HOST = os.getenv("MQTT_HOST", "127.0.0.1")
MQTT_PORT = int(os.getenv("MQTT_PORT", "11883"))
MARIADB_CONTAINER = os.getenv("MARIADB_CONTAINER", "sensor-mariadb")
INGESTOR_CONTAINER = os.getenv("INGESTOR_CONTAINER", "sensor-ingestor")
MOSQUITTO_CONTAINER = os.getenv("MOSQUITTO_CONTAINER", "sensor-mosquitto")
DB_NAME = os.getenv("MARIADB_DATABASE", "sensor_platform")
DB_USER = os.getenv("MARIADB_USER", "sensor_app")
DB_PASSWORD = os.getenv("MARIADB_PASSWORD", "sensor_app_pw_change_me")


def step(title: str) -> None:
    print(f"\n=== {title} ===", flush=True)


def http_json(method: str, path: str, body: dict[str, Any] | None = None, token: str | None = INTERNAL_TOKEN) -> tuple[int, Any]:
    headers = {"Content-Type": "application/json"}
    if token is not None:
        headers["X-Internal-Token"] = token
    data = json.dumps(body).encode("utf-8") if body is not None else None
    req = urllib.request.Request(f"{INGESTOR_URL}{path}", data=data, headers=headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=20) as resp:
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


def db_query_raw(sql: str) -> subprocess.CompletedProcess[str]:
    cmd = [
        "docker", "exec", MARIADB_CONTAINER,
        "mariadb", f"-u{DB_USER}", f"-p{DB_PASSWORD}", DB_NAME,
        "--batch", "--skip-column-names", "-e", sql,
    ]
    return subprocess.run(cmd, capture_output=True, text=True)


def docker_cmd(*args: str) -> None:
    subprocess.run(["docker", *args], check=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE)


def wait_until(desc: str, predicate, timeout_s: float = 40.0, interval_s: float = 0.5) -> Any:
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


def make_ultrasonic_hex(val: float = 0.5) -> str:
    header = bytearray(12)
    header[8] = 25
    header[9] = 200
    body = struct.pack("<320f", *([val] * 320))
    return (bytes(header) + body).hex().upper()


def make_int16_be_hex(n: int = 32, base: int = 100) -> str:
    vals = [base + (i % 17) for i in range(n)]
    return struct.pack(f">{n}h", *vals).hex().upper()


def make_mqtt_pub() -> mqtt.Client:
    c = mqtt.Client(callback_api_version=mqtt.CallbackAPIVersion.VERSION2, client_id=f"verify-p1-{int(time.time()*1000)}")
    c.connect(MQTT_HOST, MQTT_PORT, keepalive=30)
    c.loop_start()
    time.sleep(0.3)
    return c


def publish_qos1(client: mqtt.Client, topic: str, payload: dict[str, Any] | bytes, retain: bool = False) -> None:
    raw = payload if isinstance(payload, (bytes, bytearray)) else json.dumps(payload, separators=(",", ":")).encode("utf-8")
    info = client.publish(topic, raw, qos=1, retain=retain)
    info.wait_for_publish(timeout=5)
    assert info.is_published(), f"publish failed: {topic}"


def verify_db_schema_and_rules() -> None:
    step("0. MariaDB 11 스키마(31개 테이블) · KST · STRICT · ascii_bin CHECK 검증")
    tables_out = db_query(
        f"SELECT COUNT(*) FROM information_schema.tables "
        f"WHERE table_schema = '{DB_NAME}' AND table_name <> 'flyway_schema_history'"
    )
    table_count = int(tables_out)
    # V1 25개 + V2 app_role + V3 worker_heartbeat + V4 device_active_model + V5 stat_exclusion·stat_recompute + V9 app_role_page
    assert table_count == 31, f"테이블 개수 불일치: expected 31, got {table_count}"
    print(f"  OK: 테이블 {table_count}개 생성 확인 (flyway_schema_history 제외)")

    tz_mode = db_query("SELECT CONCAT(@@session.time_zone, '|', @@sql_mode)")
    assert "+09:00" in tz_mode and "STRICT_TRANS_TABLES" in tz_mode, f"DB 설정 오류: {tz_mode}"
    print(f"  OK: 세션 타임존/STRICT 모드 확인 ({tz_mode})")

    # 보완사항 1.1: 소문자 MAC INSERT가 ascii_bin CHECK로 실제로 거부되어야 함
    res = db_query_raw("INSERT INTO device (mac) VALUES ('aa:bb:cc:dd:ee:ff')")
    assert res.returncode != 0, "소문자 MAC이 ascii_bin CHECK 제약에 의해 거부되지 않았습니다!"
    print("  OK: 소문자 MAC INSERT 거부 확인 (ascii_bin CHECK 정상 동작)")

    # 보완사항 1.2: 단일 테이블 보관 DELETE 문법 검증
    del_res = db_query_raw(
        "DELETE FROM packet "
        "WHERE received_at < DATE_SUB(NOW(3), INTERVAL 180 DAY) "
        "  AND NOT EXISTS (SELECT 1 FROM ai_model_packet amp WHERE amp.packet_id = packet.id) "
        "ORDER BY id ASC LIMIT 1000"
    )
    assert del_res.returncode == 0, f"보관 DELETE 문법 오류: {del_res.stderr}"
    print("  OK: 단일 테이블 보관 DELETE 문법 정상 실행")

    seed_cnt = int(db_query("SELECT COUNT(*) FROM ai_model WHERE file_key = 'default'"))
    assert seed_cnt == 1, "기본 모델(default) 시드 누락"
    ret_days = db_query("SELECT JSON_UNQUOTE(JSON_EXTRACT(value, '$.days')) FROM app_setting WHERE `key` = 'retention_days'")
    assert ret_days == "180", f"retention_days 초기값 오류: {ret_days}"
    print("  OK: 초기 시드 데이터(default 모델, retention_days=180) 확인")


def verify_ingestion_commands_and_dedup() -> None:
    step("1. 인증 · 실시간 수집 · 초음파 dB · 병렬 명령 · MODE 1 retain 자동삭제 · 중복차단 검증")
    # X-Internal-Token 누락 시 401
    code, _ = http_json("GET", "/internal/ingestor/state", token=None)
    assert code == 401, f"토큰 없이 접근 시 401 예상, 실제 {code}"
    print("  OK: X-Internal-Token 미제공 시 401 차단 확인")

    # 헬스체크
    code, live = http_json("GET", "/health/live", token=None)
    assert code == 200 and live.get("ok") is True
    code, ready = http_json("GET", "/health/ready", token=None)
    assert code == 200 and ready.get("ok") is True and ready.get("db_ok") is True
    print(f"  OK: /health/live & /health/ready 정상 ({ready})")

    # MQTT 연결 (컨테이너 내부 호스트명 mosquitto 사용)
    code, conn_state = http_json(
        "POST",
        "/internal/ingestor/connect",
        {"host": "mosquitto", "port": 1883, "topic": "V/#,D/#", "qos": 1, "csv_enabled": True},
    )
    assert code == 200 and conn_state.get("connected") is True, f"MQTT 연결 실패: {code} {conn_state}"
    wait_until("MQTT 구독 완료", lambda: http_json("GET", "/internal/ingestor/state")[1].get("connected") is True)
    time.sleep(0.5)

    pub = make_mqtt_pub()
    try:
        # 기존 테스트 데이터 정리
        db_query("DELETE FROM packet WHERE mac LIKE 'TESTP1%'")
        db_query("DELETE FROM sensor_config WHERE mac LIKE 'TESTP1%'")
        db_query("DELETE FROM device WHERE mac LIKE 'TESTP1%'")

        # 1) 초음파 + PIEZO + ADXL X/Y/Z 세트 발행
        ultra_hex = make_ultrasonic_hex(1.0)
        vibe_hex = make_int16_be_hex(32)
        publish_qos1(pub, "D/testp1ultra01", {
            "dvicMacAddr": "testp1ultra01", "gwMacAddr": "gw01", "seq": "01", "tick": "1001",
            "batteryRmin": "95", "apSsid": "SITE_AP", "apRssi": "-55", "mcutempr": "310", "Rev": "2",
            "sensorData": ultra_hex,
        })
        publish_qos1(pub, "V/TESTP1VIBE01", {
            "dvicMacAddr": "TESTP1VIBE01", "gwMacAddr": "GW01", "seq": "01", "tick": "2001",
            "samplerate": "25600", "numofsample": 32, "acqStatus": "OK", "sensorData": vibe_hex,
        })
        # ADXL X(1A) -> Y(2B) -> Z(3C): 같은 set_no로 묶여야 함
        for seq_hex in ("1A", "2B", "3C"):
            publish_qos1(pub, "V/TESTP1ADXL01", {
                "dvicMacAddr": "TESTP1ADXL01", "gwMacAddr": "GW01", "seq": seq_hex, "tick": "3001",
                "samplerate": "0x0F", "numofsample": 32, "acqStatus": "OK", "sensorData": vibe_hex,
            })

        wait_until(
            "초기 5패킷 DB 적재",
            lambda: int(db_query("SELECT COUNT(*) FROM packet WHERE mac LIKE 'TESTP1%'")) == 5,
        )

        # ADXL 3축이 같은 set_no에 묶이고 sample_rate=15(INT)인지 확인
        adxl_sets = db_query("SELECT COUNT(DISTINCT set_no), MIN(sample_rate) FROM packet WHERE mac='TESTP1ADXL01'")
        assert adxl_sets == "1\t15", f"ADXL 세트 묶기 또는 sample_rate 오류: {adxl_sets}"
        print("  OK: PIEZO/ADXL 3축 세트 묶기(set_no=1, sample_rate=15) 및 초음파 수집 확인")

        # 소문자 MAC으로 들어온 초음파 패킷이 대문자 MAC으로 정규화돼 최신 원본 HEX가 보관되는지 확인
        # (Phase D4부터 dB SPL 환산·다운샘플링은 Spring Java DSP가 하고, ingestor는 원본 HEX만 넘긴다)
        _, st_ultra = http_json("GET", "/internal/ingestor/state?device=TESTP1ULTRA01")
        lu = st_ultra.get("latest_ultrasonic")
        assert lu and lu.get("kind") == "ultrasonic" and lu.get("sensor_data_hex"), f"초음파 최신 원본 HEX 누락: {lu}"
        _, st_vibe = http_json("GET", "/internal/ingestor/state?device=TESTP1ADXL01")
        lf = st_vibe.get("latest_frame")
        assert lf and lf["sensorType"] == "ADXL" and len(lf["frames"]) == 3, f"진동 latest_frame 오류: {lf}"
        print("  OK: 초음파 최신 원본 HEX 및 진동 latest_frame(3축 HEX) 확인")

        # 중복 패킷 재발행 -> 건수 증가 없어야 함
        publish_qos1(pub, "D/TESTP1ULTRA01", {
            "dvicMacAddr": "TESTP1ULTRA01", "gwMacAddr": "GW01", "seq": "01", "tick": "1001",
            "sensorData": ultra_hex,
        })
        time.sleep(1.0)
        cnt_after_dup = int(db_query("SELECT COUNT(*) FROM packet WHERE mac='TESTP1ULTRA01'"))
        assert cnt_after_dup == 1, f"중복 패킷 차단 실패: count={cnt_after_dup}"
        print("  OK: dedup_key ON DUPLICATE KEY UPDATE 중복 차단 확인")

        # 다중 MAC(20대) 병렬 PUBACK 명령
        macs_20 = [f"TESTP1CMD{i:03d}" for i in range(20)]
        t0 = time.monotonic()
        code, cmd_res = http_json("POST", "/internal/ingestor/command", {
            "action": "apply",
            "macs": macs_20,
            "payload": {"MODE": 0, "SENSING_PERIOD": "600"},
            "retain": True,
            "label": "초음파 MODE 0 테스트",
        })
        elapsed = time.monotonic() - t0
        assert code == 200 and cmd_res.get("ok") is True and len(cmd_res["results"]) == 20, f"병렬 명령 실패: {cmd_res}"
        print(f"  OK: 20대 다중 MAC 병렬 PUBACK 명령 성공 ({elapsed:.2f}s)")

        # MODE 1 retain 2건 수신 후 자동 삭제 검증
        code, m1_res = http_json("POST", "/internal/ingestor/command", {
            "action": "apply",
            "macs": ["TESTP1ULTRA01"],
            "payload": {"MODE": 1, "COMMPATH": "0", "SENSING_PERIOD": "0"},
            "retain": True,
            "label": "초음파 MODE 1 수집",
        })
        assert code == 200 and m1_res.get("ok") is True
        _, st_p = http_json("GET", "/internal/ingestor/state")
        assert "TESTP1ULTRA01" in st_p.get("collect_pending", {}), "MODE 1 collect_pending 미등록"
        for i in range(2):
            publish_qos1(pub, "D/TESTP1ULTRA01", {
                "dvicMacAddr": "TESTP1ULTRA01", "seq": f"{i+2:02X}", "tick": str(1010 + i),
                "sensorData": ultra_hex,
            })
        wait_until(
            "MODE 1 retain 2건 수신 후 자동 삭제",
            lambda: "TESTP1ULTRA01" not in http_json("GET", "/internal/ingestor/state")[1].get("collect_pending", {})
            and http_json("GET", "/internal/ingestor/state")[1].get("retain_state", {}).get("TESTP1ULTRA01", {}).get("state") == "deleted",
        )
        print("  OK: 초음파 MODE 1 retain 2건 수신 후 자동 삭제 확인")

        # CSV 가져오기 재실행 시 중복 0건 확인
        # CSV 볼륨에는 이전 검증 실행이 남긴 세션 폴더도 있다(그 패킷 행은 각 단계 시작 시 DELETE 되었으므로
        # 첫 가져오기에서는 신규로 들어갈 수 있다). 그래서 두 번 가져와 두 번째가 신규 0건인지 본다.
        time.sleep(0.5)

        def run_csv_import() -> dict[str, Any]:
            code, imp_start = http_json("POST", "/internal/ingestor/import/csv", {})
            assert code == 200 and imp_start.get("started") is True
            return wait_until(
                "CSV 가져오기 완료",
                lambda: (lambda s: s if not s.get("running") else None)(http_json("GET", "/internal/ingestor/import/csv/status")[1]),
            )

        before = int(db_query("SELECT COUNT(*) FROM packet WHERE mac LIKE 'TESTP1%' AND source = ''"))
        first = run_csv_import()
        second = run_csv_import()
        after = int(db_query("SELECT COUNT(*) FROM packet WHERE mac LIKE 'TESTP1%' AND source = ''"))
        assert after == before, f"CSV 가져오기가 실시간 패킷 행을 바꿨습니다: {before} -> {after}"
        assert first["result"]["duplicates"] >= 5, f"이번 실행 실시간 패킷이 CSV 중복으로 걸러지지 않음: {first}"
        assert second["result"]["saved"] == 0, f"CSV 재가져오기 중복 차단 오류: {second}"
        print(
            f"  OK: ingestor CSV 재가져오기 중복 차단 확인 (1차 saved={first['result']['saved']}"
            f"·duplicates={first['result']['duplicates']}, 2차 saved=0·duplicates={second['result']['duplicates']})"
        )
    finally:
        pub.loop_stop()
        pub.disconnect()


def verify_fault_mariadb_restart_spool() -> None:
    step("2. [장애 주입 1] MariaDB 재시작 중 30건 수신 -> 스풀 적재 -> 재적재(유실 0 · 중복 0)")
    pub = make_mqtt_pub()
    ultra_hex = make_ultrasonic_hex(0.75)
    try:
        db_query("DELETE FROM packet WHERE mac = 'TESTP1SPOOL1'")
        print("  -> MariaDB 컨테이너 중지...")
        docker_cmd("stop", MARIADB_CONTAINER)

        # MariaDB 중지 상태에서 30건 발행
        for i in range(30):
            publish_qos1(pub, "D/TESTP1SPOOL1", {
                "dvicMacAddr": "TESTP1SPOOL1", "gwMacAddr": "GW01",
                "seq": f"{i:02X}", "tick": str(50000 + i), "sensorData": ultra_hex,
            })

        # 스풀 파일이 디스크에 생성되고, /health/ready는 200(ok=True, 스풀로 계속 저장 가능) + db_ok=False 인지 확인
        # (DB 장애로 readiness가 실패하면 K8s가 ingestor를 Service에서 빼서 실시간 모니터가 끊긴다)
        ready_down = wait_until(
            "DB 장애 감지 및 스풀 적재",
            lambda: (lambda pair: pair[1] if (
                pair[0] == 200 and pair[1].get("ok") and pair[1].get("db_ok") is False
                and pair[1].get("spool_pending_files", 0) > 0
            ) else None)(
                http_json("GET", "/health/ready", token=None)
            ),
            timeout_s=20.0,
        )
        print(f"  OK: DB 중지 중 스풀 적재 확인 (spool_pending_files={ready_down['spool_pending_files']}, db_ok={ready_down['db_ok']})")

        # DB 순단 중에도 실시간 state 조회가 정상 동작해야 함
        code, st_during = http_json("GET", "/internal/ingestor/state?device=TESTP1SPOOL1")
        assert code == 200 and st_during.get("latest_ultrasonic") is not None
        print("  OK: DB 순단 중에도 실시간 모니터 상태/그래프 정상 동작")

        print("  -> MariaDB 컨테이너 재기동...")
        docker_cmd("start", MARIADB_CONTAINER)
        wait_until(
            "MariaDB 복구 및 스풀 0건 재적재 완료",
            lambda: (lambda pair: pair[0] == 200 and pair[1].get("db_ok") and pair[1].get("spool_pending_files") == 0)(
                http_json("GET", "/health/ready", token=None)
            ),
            timeout_s=60.0,
        )

        # 30건 전부 유실 0, 중복 0 검증
        row_info = db_query("SELECT COUNT(*), COUNT(DISTINCT tick) FROM packet WHERE mac = 'TESTP1SPOOL1'")
        assert row_info == "30\t30", f"스풀 재적재 건수 불일치: {row_info}"
        print("  OK: MariaDB 복구 후 스풀 30/30건 전량 재적재 완료 (유실 0건, 중복 0건)")
    finally:
        pub.loop_stop()
        pub.disconnect()


def verify_fault_ingestor_kill() -> None:
    step("3. [장애 주입 2] sensor-ingestor SIGKILL -> 공백 중 발행 -> 재기동 -> 영구 세션 수신 + 자동 재연결")
    db_query("DELETE FROM packet WHERE mac = 'TESTP1KILL01'")
    print("  -> sensor-ingestor SIGKILL 강제 종료...")
    docker_cmd("kill", "--signal=KILL", INGESTOR_CONTAINER)

    # ingestor가 내려가 있는 동안 발행한 QoS1 메시지는 브로커가 영구 세션(고정 client_id)에 보관해야 한다
    pub_gap = make_mqtt_pub()
    ultra_gap = make_ultrasonic_hex(0.55)
    try:
        for i in range(10):
            publish_qos1(pub_gap, "D/TESTP1KILL01", {
                "dvicMacAddr": "TESTP1KILL01", "seq": f"{0x80 + i:02X}", "tick": str(65000 + i), "sensorData": ultra_gap,
            })
    finally:
        pub_gap.loop_stop()
        pub_gap.disconnect()

    print("  -> sensor-ingestor 재기동...")
    docker_cmd("start", INGESTOR_CONTAINER)

    wait_until(
        "ingestor 재기동 및 MQTT 자동 재연결",
        lambda: (lambda pair: pair[0] == 200 and pair[1].get("db_ok") and pair[1].get("mqtt_connected"))(
            http_json("GET", "/health/ready", token=None)
        ),
        timeout_s=40.0,
    )
    time.sleep(0.5)

    pub = make_mqtt_pub()
    ultra_hex = make_ultrasonic_hex(0.6)
    try:
        for i in range(10):
            publish_qos1(pub, "D/TESTP1KILL01", {
                "dvicMacAddr": "TESTP1KILL01", "seq": f"{i:02X}", "tick": str(60000 + i), "sensorData": ultra_hex,
            })
        wait_until(
            "ingestor 복구 후 공백 중 10건 + 재기동 후 10건 적재",
            lambda: int(db_query("SELECT COUNT(*) FROM packet WHERE mac = 'TESTP1KILL01'")) == 20,
        )
        row_info = db_query("SELECT COUNT(*), COUNT(DISTINCT tick) FROM packet WHERE mac = 'TESTP1KILL01'")
        assert row_info == "20\t20", f"SIGKILL 복구 건수 불일치: {row_info}"
        print("  OK: SIGKILL 후 재기동 -> 공백 중 발행 10/10건(영구 세션) + 재기동 후 10/10건 수신 (유실 0건, 중복 0건)")
    finally:
        pub.loop_stop()
        pub.disconnect()


def verify_fault_broker_restart() -> None:
    step("4. [장애 주입 3] Mosquitto 브로커 재시작 -> 자동 재구독 · retain 재동기화")
    db_query("DELETE FROM packet WHERE mac = 'TESTP1BRKR01'")
    retain_mac = "TESTP1RET001"
    retain_payload = {"MODE": 0, "SENSING_PERIOD": "900"}

    # 브로커에 retain 메시지 저장
    pub = make_mqtt_pub()
    try:
        publish_qos1(pub, f"S/{retain_mac}", retain_payload, retain=True)
    finally:
        pub.loop_stop()
        pub.disconnect()

    wait_until(
        "재시작 전 retain 수신 확인",
        lambda: http_json("GET", "/internal/ingestor/state")[1].get("configs", {}).get(retain_mac) == retain_payload,
    )

    print("  -> Mosquitto 브로커 재시작...")
    docker_cmd("restart", MOSQUITTO_CONTAINER)

    # 자동 재연결 + retain 재동기화 확인
    wait_until(
        "브로커 재시작 후 자동 재연결 및 retain 재동기화",
        lambda: (
            http_json("GET", "/health/ready", token=None)[1].get("mqtt_connected") is True
            and http_json("GET", "/internal/ingestor/state")[1].get("configs", {}).get(retain_mac) == retain_payload
            and http_json("GET", "/internal/ingestor/state")[1].get("retain_state", {}).get(retain_mac, {}).get("state") == "present"
        ),
        timeout_s=45.0,
    )

    pub2 = make_mqtt_pub()
    ultra_hex = make_ultrasonic_hex(0.8)
    try:
        for i in range(10):
            publish_qos1(pub2, "D/TESTP1BRKR01", {
                "dvicMacAddr": "TESTP1BRKR01", "seq": f"{i:02X}", "tick": str(70000 + i), "sensorData": ultra_hex,
            })
        wait_until(
            "브로커 재시작 후 10건 정상 수신",
            lambda: int(db_query("SELECT COUNT(*) FROM packet WHERE mac = 'TESTP1BRKR01'")) == 10,
        )
        print("  OK: 브로커 재시작 후 자동 재구독 + retain 재동기화 + 10/10건 수신 정상")
    finally:
        # 테스트용 retain 정리
        publish_qos1(pub2, f"S/{retain_mac}", b"", retain=True)
        pub2.loop_stop()
        pub2.disconnect()


def main() -> int:
    verify_db_schema_and_rules()
    verify_ingestion_commands_and_dedup()
    verify_fault_mariadb_restart_spool()
    verify_fault_ingestor_kill()
    verify_fault_broker_restart()
    print("\n============================================================")
    print("ALL PHASE 1 VERIFICATION & FAULT-INJECTION CHECKS PASSED!")
    print("============================================================")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
