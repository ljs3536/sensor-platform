"""실센서 재부팅 시 tick/seq 초기화 동작 실측 도구 (Phase 1 완료 기준 ① 지원).

사용법:
    python tools/observe_tick_seq.py --host 127.0.0.1 --port 1883 --topic "V/#,D/#" --mac AA586F312070

실제 센서의 전원을 껐다 켠 뒤 수신되는 tick·seq 값과 dedup_key 충돌 여부를 실시간으로 출력한다.
충돌이 관찰되면 DEDUP_BUCKET_MODE=hour 또는 추가 키 요소로 보정한다.
"""

from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

import paho.mqtt.client as mqtt

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from app.config import format_dt_ms
from app.decode import classify_ultrasonic, classify_vibration, normalize_mac
from app.dedup import build_dedup_key


def _parse_tick(text: str) -> int | None:
    """tick 문자열을 정수로 해석한다(10진수 우선, 0x 접두 16진수 허용)."""
    value = text.strip()
    if value.isdigit():
        return int(value)
    if value.lower().startswith("0x"):
        try:
            return int(value, 16)
        except ValueError:
            return None
    return None


def main() -> int:
    parser = argparse.ArgumentParser(description="실센서 재부팅 시 tick/seq 및 dedup_key 충돌 실측")
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=1883)
    parser.add_argument("--topic", default="V/#,D/#")
    parser.add_argument("--mac", default="", help="특정 MAC만 필터링 (비우면 전체)")
    parser.add_argument("--bucket-mode", default="day", choices=("day", "hour", "minute"))
    args = parser.parse_args()

    filter_mac = normalize_mac(args.mac)
    seen_keys: dict[str, str] = {}
    # ADXL은 X/Y/Z 축마다 프레임이 따로 오므로 (mac, 종류, 축) 단위로 직전 tick을 비교한다
    last_tick_by_stream: dict[tuple[str, str, str], int] = {}

    client = mqtt.Client(callback_api_version=mqtt.CallbackAPIVersion.VERSION2, client_id="tick-seq-observer")

    def on_connect(c, _u, _f, rc, *_r):
        topics = [(t.strip(), 1) for t in args.topic.split(",") if t.strip()]
        c.subscribe(topics)
        print(f"[CONNECTED] {args.host}:{args.port} topics={topics} bucket_mode={args.bucket_mode}", flush=True)

    def on_message(_c, _u, msg):
        try:
            obj = json.loads(msg.payload.decode("utf-8"))
        except Exception:
            return
        if not isinstance(obj, dict):
            return
        mac = normalize_mac(obj.get("dvicMacAddr") or obj.get("deviceId") or "")
        if filter_mac and mac != filter_mac:
            return

        if classify_ultrasonic(obj, msg.topic):
            sensor_type, axis = "ULTRASONIC", "H"
        else:
            vib = classify_vibration(obj)
            if not vib:
                return
            kind, _ = vib
            sensor_type = "ADXL" if kind.startswith("ADXL") else "PIEZO"
            axis = kind.split("-")[-1] if kind.startswith("ADXL-") else "PIEZO"

        now_str = format_dt_ms()
        tick = str(obj.get("tick") if obj.get("tick") is not None else "")
        seq = str(obj.get("seq") if obj.get("seq") is not None else "")
        key = build_dedup_key(
            mac=mac,
            sensor_type=sensor_type,
            axis=axis,
            received_at=now_str,
            tick=tick,
            seq=seq,
            sensor_data_hex="".join(str(obj.get("sensorData") or "").split()),
            bucket_mode=args.bucket_mode,
        )

        reboot_note = ""
        t_int = _parse_tick(tick)
        if t_int is not None:
            stream = (mac, sensor_type, axis)
            prev = last_tick_by_stream.get(stream)
            if prev is not None and t_int < prev:
                reboot_note = f" [TICK RESET DETECTED: {prev} -> {t_int}]"
            last_tick_by_stream[stream] = t_int

        collision_note = ""
        if key in seen_keys:
            collision_note = f" [COLLISION with {seen_keys[key]}!]"
        else:
            seen_keys[key] = now_str

        print(
            f"{now_str} mac={mac} type={sensor_type}/{axis} tick={tick!r} seq={seq!r} key={key}{reboot_note}{collision_note}",
            flush=True,
        )

    client.on_connect = on_connect
    client.on_message = on_message
    client.connect(args.host, args.port, keepalive=30)
    try:
        client.loop_forever()
    except KeyboardInterrupt:
        print(f"\n관찰 종료: 총 고유 키 {len(seen_keys)}건")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
