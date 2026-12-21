"""Phase 1 sensor-ingestor 단위 테스트 (표준 unittest 기반)."""

from __future__ import annotations

import struct
import tempfile
import time
import unittest
from pathlib import Path
from unittest.mock import MagicMock

import numpy as np
import paho.mqtt.client as mqtt

from app.commands import (
    build_vibration_config,
    checked_sensor_type,
    command_text,
    normalize_command_macs,
    publish_parallel_puback,
    ultrasonic_config,
)
from app.decode import (
    classify_ultrasonic,
    classify_vibration,
    decode_piezo_samples,
    decode_ultrasonic_samples,
    decode_vibration_samples,
    inspect_vibration_protocol,
    normalize_mac,
    parse_sample_rate_int,
)
from app.dedup import build_dedup_key
from app.grouping import continues_set, seq_low
from app.spool import SpoolStore


def make_ultrasonic_hex(start_khz: int = 25, step_hz: int = 200, val: float = 1.0, stuff_7e: bool = False) -> str:
    header = bytearray(12)
    header[8] = start_khz & 0xFF
    header[9] = step_hz & 0xFF
    body = struct.pack("<320f", *([val] * 320))
    raw = bytes(header) + body
    if stuff_7e:
        # 0x7E -> 0x7D 0x5E, 0x7D -> 0x7D 0x5D
        stuffed = bytearray()
        for b in raw:
            if b == 0x7E:
                stuffed.extend((0x7D, 0x5E))
            elif b == 0x7D:
                stuffed.extend((0x7D, 0x5D))
            else:
                stuffed.append(b)
        # 강제로 1바이트 이상 escape가 생기도록 헤더 0번을 0x7E로 치환 후 다시 인코딩
        header[0] = 0x7E
        raw = bytes(header) + body
        stuffed = bytearray()
        for b in raw:
            if b == 0x7E:
                stuffed.extend((0x7D, 0x5E))
            elif b == 0x7D:
                stuffed.extend((0x7D, 0x5D))
            else:
                stuffed.append(b)
        return stuffed.hex().upper()
    return raw.hex().upper()


def make_int16_be_hex(values: list[int]) -> str:
    return struct.pack(f">{len(values)}h", *values).hex().upper()


class TestDecodeAndClassification(unittest.TestCase):
    def test_ultrasonic_decode_plain_and_escaped(self) -> None:
        hx = make_ultrasonic_hex(25, 200, 0.5, stuff_7e=False)
        samples, freq, meta = decode_ultrasonic_samples(hx)
        self.assertEqual(len(samples), 320)
        self.assertAlmostEqual(float(samples[0]), 0.5, places=5)
        self.assertAlmostEqual(float(freq[0]), 25.0)
        self.assertAlmostEqual(float(freq[-1]), 25.0 + 319 * 0.2, places=4)
        self.assertEqual(meta["escape_mode"], "already_unescaped_by_length")

        hx_esc = make_ultrasonic_hex(25, 200, 0.25, stuff_7e=True)
        samples2, _freq2, meta2 = decode_ultrasonic_samples(hx_esc)
        self.assertEqual(meta2["escape_mode"], "fallback_unescape")
        self.assertAlmostEqual(float(samples2[10]), 0.25, places=5)

    def test_vibration_classification_and_decode(self) -> None:
        raw_hex = make_int16_be_hex([100, -200, 32767, -32768])
        obj = {
            "dvicMacAddr": "aa:bb:cc:dd:ee:01",
            "samplerate": "0x0F",
            "numofsample": 4,
            "seq": "1A",
            "acqStatus": "OK",
            "sensorData": raw_hex,
        }
        # D/ 토픽이어도 samplerate+numofsample이 있으면 진동이지 초음파가 아니다
        self.assertFalse(classify_ultrasonic(obj, "D/AABBCCDDEE01"))
        self.assertEqual(classify_vibration(obj), ("ADXL-X", 0xA))
        new_proto, warnings = inspect_vibration_protocol(obj)
        self.assertTrue(new_proto)
        self.assertEqual(warnings, [])
        arr = decode_vibration_samples(raw_hex, 4)
        np.testing.assert_array_equal(arr, np.array([100.0, -200.0, 32767.0, -32768.0]))

        # ADXL 코드값 정수 변환 확인 (MariaDB INT 컬럼 호환)
        self.assertEqual(parse_sample_rate_int("0x0F"), 15)
        self.assertEqual(parse_sample_rate_int("0F"), 15)
        self.assertEqual(parse_sample_rate_int("3200"), 3200)
        self.assertIsNone(parse_sample_rate_int(""))

    def test_piezo_new_vs_legacy_and_protocol_warnings(self) -> None:
        # 0x7D5E 패턴은 신규 프로토콜에서 escape 복원하지 않아야 함
        raw_hex = "7D5E0001"
        s_new = decode_piezo_samples(raw_hex, 2, new_protocol=True)
        self.assertEqual(len(s_new), 2)
        self.assertEqual(int(s_new[0]), 0x7D5E)

        bad_obj = {"acqStatus": "ACQ_TIMEOUT", "numofsample": 2, "sensorData": "0001"}
        new_proto, warnings = inspect_vibration_protocol(bad_obj)
        self.assertTrue(new_proto)
        self.assertTrue(any("ACQ_TIMEOUT" in w for w in warnings))
        self.assertTrue(any("길이 불일치" in w for w in warnings))

    def test_ultrasonic_empty_samplerate_not_vibration(self) -> None:
        obj = {"sensorData": make_ultrasonic_hex(), "samplerate": "", "numofsample": "", "seq": "01"}
        self.assertTrue(classify_ultrasonic(obj, "D/TESTMAC00001"))
        self.assertIsNone(classify_vibration(obj))

    def test_normalize_mac(self) -> None:
        self.assertEqual(normalize_mac("  ab:cd:ef  "), "AB:CD:EF")


class TestGroupingAndDedup(unittest.TestCase):
    def test_adxl_continues_set(self) -> None:
        self.assertTrue(continues_set("X", seq_low("1A"), "Y", seq_low("2B")))
        self.assertTrue(continues_set("Y", seq_low("2B"), "Z", seq_low("3C")))
        self.assertTrue(continues_set("X", seq_low("1A"), "Z", seq_low("3C")))  # Y 누락 허용
        self.assertTrue(continues_set("X", seq_low("1F"), "Y", seq_low("20")))  # 4bit wrap
        self.assertFalse(continues_set("Z", seq_low("3C"), "X", seq_low("1D")))
        self.assertFalse(continues_set("X", seq_low("1A"), "X", seq_low("1B")))

    def test_dedup_key_live_and_csv_match(self) -> None:
        live_key = build_dedup_key(
            mac="aa586f312070",
            sensor_type="ULTRASONIC",
            axis="H",
            received_at="2026-12-14 18:10:05.123",
            tick="12345",
            seq="07",
            source="",
        )
        csv_key = build_dedup_key(
            mac="AA586F312070",
            sensor_type="ULTRASONIC",
            axis="H",
            received_at="2026-12-14T18:10:05.123",
            tick="12345",
            seq="07",
            source="csv",
            csv_file_hash="deadbeef",
            csv_lineno=10,
        )
        self.assertEqual(live_key, "AA586F312070|ULTRASONIC|H|20261214|12345|07")
        self.assertEqual(live_key, csv_key)

        csv_no_tick = build_dedup_key(
            mac="AA586F312070",
            sensor_type="ULTRASONIC",
            axis="H",
            received_at="2026-12-14 18:10:05.123",
            tick="",
            seq="",
            source="csv",
            csv_file_hash="abcdef1234567890",
            csv_lineno=42,
        )
        self.assertEqual(csv_no_tick, "csv|abcdef1234567890|42")

        hour_key = build_dedup_key(
            mac="AA586F312070",
            sensor_type="PIEZO",
            axis="PIEZO",
            received_at="2026-12-14 18:10:05.123",
            tick="100",
            seq="01",
            bucket_mode="hour",
        )
        self.assertEqual(hour_key, "AA586F312070|PIEZO|PIEZO|2026121418|100|01")

    def test_dedup_key_seq_only_does_not_drop_wrapped_seq(self) -> None:
        def key(at: str, data: str, seq: str = "10") -> str:
            return build_dedup_key(
                mac="165874312270", sensor_type="ADXL", axis="X", received_at=at, tick="", seq=seq, sensor_data_hex=data
            )

        first = key("2026-12-21 14:35:53.763", "0A0B")
        # 같은 내용이 같은 분 안에 다시 오면(QoS1 재전송) 중복
        self.assertEqual(first, key("2026-12-21 14:35:59.001", "0a0b"))
        # 4비트 seq가 한 바퀴 돌아 같은 값이 된 다른 측정은 중복이 아니다(같은 분이어도)
        self.assertNotEqual(first, key("2026-12-21 14:35:55.000", "0A0C"))
        # 같은 데이터를 나중에 다시 보내도 새 수신으로 저장한다
        self.assertNotEqual(first, key("2026-12-21 15:28:35.326", "0A0B"))


class TestSpoolStore(unittest.TestCase):
    def test_spool_store_crash_safe(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            store = SpoolStore(Path(tmp), max_records_per_file=2)
            p1 = store.append("packet", {"mac": "M1", "seq": "01"})
            p2 = store.append("packet", {"mac": "M1", "seq": "02"})
            p3 = store.append("packet", {"mac": "M1", "seq": "03"})
            self.assertEqual(p1, p2)
            self.assertNotEqual(p2, p3)
            # 깨진 꼬리 줄(SIGKILL 시뮬레이션) 추가
            with open(p3, "a", encoding="utf-8") as fp:
                fp.write('{"op":"packet","data":{"mac":')
            files = store.list_pending_files()
            self.assertEqual(len(files), 2)
            recs = [rec for f in files for _, rec in store.iter_records(f)]
            self.assertEqual(len(recs), 3)
            self.assertEqual([r["data"]["seq"] for r in recs], ["01", "02", "03"])
            for f in files:
                store.remove(f)
            self.assertEqual(store.pending_count(), 0)


class TestCommands(unittest.TestCase):
    def test_ultrasonic_and_vibration_validation(self) -> None:
        self.assertEqual(ultrasonic_config(0, "0", "600"), {"MODE": 0, "SENSING_PERIOD": "600"})
        self.assertEqual(
            ultrasonic_config(1, "1", "0"),
            {"MODE": 1, "COMMPATH": "1", "SENSING_PERIOD": "0"},
        )
        with self.assertRaises(ValueError):
            ultrasonic_config(2, "0", "600")
        with self.assertRaises(ValueError):
            ultrasonic_config(0, "0", "30")

        self.assertEqual(checked_sensor_type("PIEZO", "1"), "1")
        with self.assertRaises(ValueError):
            checked_sensor_type("PIEZO", "2")
        cfg = build_vibration_config("ADXL", 60, "3200 Hz + 8192", sensor_type="2", g_range="16")
        self.assertEqual(cfg["MEMS_SAMPLE_RATE"], "0F")
        self.assertEqual(cfg["MEMS_G_RANGE"], "3")
        self.assertLessEqual(len(command_text(cfg).encode("utf-8")) + 1, 1024)

    def test_normalize_macs_and_parallel_puback_100(self) -> None:
        macs = [f"aa:bb:cc:dd:ee:{i:02x}" for i in range(100)]
        norm = normalize_command_macs(macs)
        self.assertEqual(len(norm), 100)
        self.assertEqual(norm[0], "AABBCCDDEE00")
        with self.assertRaises(ValueError):
            normalize_command_macs(macs + ["AABBCCDDEEFF"])

        mock_client = MagicMock()

        def fake_publish(topic, body, qos=1, retain=True):
            info = MagicMock()
            info.rc = mqtt.MQTT_ERR_SUCCESS
            info.is_published.return_value = True
            return info

        mock_client.publish.side_effect = fake_publish
        results = publish_parallel_puback(
            mock_client,
            norm,
            b'{"MODE":0,"SENSING_PERIOD":"600"}',
            qos=1,
            retain=True,
            wait_puback=True,
            deadline_monotonic=time.monotonic() + 15.0,
        )
        self.assertEqual(len(results), 100)
        self.assertTrue(all(r["ok"] for r in results))
        self.assertEqual(mock_client.publish.call_count, 100)


if __name__ == "__main__":
    unittest.main(verbosity=2)
