"""통합 CSV 기록기: 진동(PIEZO·ADXL-X/Y/Z) + 초음파(ULTRASONIC) HEX 및 decoded CSV 저장.

기존 web_db/src/save_csv.py 와 web_ultrasonic/src/save_csv.py 의 열 이름·규칙을 통합했다.
"""

from __future__ import annotations

import csv
import queue
import sys
import threading
import time
from pathlib import Path
from typing import Any

from app.config import now_kst
from app.decode import safe_filename
from app.grouping import continues_set, seq_low


class CsvWriter:
    """수신 패킷을 CSV_DIR/YYYYMMDD_HHMMSS 에 HEX CSV와 decoded CSV로 나눠 쓴다."""

    def __init__(self, csv_dir: Path, maxsize: int = 4000) -> None:
        self.csv_dir = Path(csv_dir)
        self.csv_dir.mkdir(parents=True, exist_ok=True)
        self.queue: queue.Queue[dict[str, Any]] = queue.Queue(maxsize=maxsize)
        self.session_dir: Path | None = None
        self.saved = 0
        self.errors = 0
        self.enabled = True
        self._last_err_log = 0.0
        self._stop = threading.Event()
        self._thread = threading.Thread(target=self._loop, name="csv-writer", daemon=True)
        self._thread.start()

    def start_session(self) -> Path:
        stamp = now_kst().strftime("%Y%m%d_%H%M%S")
        path = self.csv_dir / stamp
        path.mkdir(parents=True, exist_ok=True)
        self.session_dir = path
        self.saved = 0
        self.errors = 0
        try:
            self.queue.put_nowait({"_reset": True})
        except queue.Full:
            pass
        return path

    def close_session(self) -> None:
        self.session_dir = None
        try:
            self.queue.put_nowait({"_close": True})
        except queue.Full:
            pass

    def shutdown(self, timeout: float = 5.0) -> None:
        self.close_session()
        self._stop.set()
        self._thread.join(timeout=timeout)

    def submit(self, item: dict[str, Any]) -> None:
        session = self.session_dir
        if self.enabled and session is not None:
            payload = dict(item, _session_dir=session)
            try:
                self.queue.put_nowait(payload)
            except queue.Full:
                self.errors += 1
                self._log_error("CSV 기록 큐가 가득 차 패킷을 건너뛰었습니다")

    def _log_error(self, message: str) -> None:
        now = time.monotonic()
        if now - self._last_err_log >= 30.0:
            self._last_err_log = now
            print(f"[CsvWriter] {message}", file=sys.stderr, flush=True)

    def _loop(self) -> None:
        files: dict[str, Any] = {}
        writers: dict[str, Any] = {}
        counters: dict[tuple[str, str], int] = {}
        adxl_last: dict[str, tuple[str, int | None, int]] = {}

        def packet_number(item: dict[str, Any]) -> int:
            kind = str(item.get("kind") or "")
            if kind.startswith("ADXL-"):
                device = str(item["device"])
                axis = str(item["axis"]).upper()
                low = seq_low(item.get("seq"))
                last = adxl_last.get(device)
                if last is not None and continues_set(last[0], last[1], axis, low):
                    number = last[2]
                else:
                    number = (last[2] if last else 0) + 1
                adxl_last[device] = (axis, low, number)
                return number
            key = (str(item["device"]), kind)
            counters[key] = counters.get(key, 0) + 1
            return counters[key]

        def writer_for(path: Path, header: list[str]):
            key = str(path)
            if key not in files:
                is_new = not path.exists() or path.stat().st_size == 0
                handle = path.open("a", newline="", encoding="utf-8-sig")
                files[key] = handle
                writers[key] = csv.writer(handle)
                if is_new:
                    writers[key].writerow(header)
                    handle.flush()
            return writers[key], files[key]

        def close_all() -> None:
            for handle in files.values():
                try:
                    handle.flush()
                    handle.close()
                except Exception:
                    pass
            files.clear()
            writers.clear()
            counters.clear()
            adxl_last.clear()

        vibe_common = [
            "packet_no", "received_at", "source", "dvicMacAddr", "gwMacAddr",
            "sensor_type", "axis", "seq", "tick", "batteryRmin", "samplerate",
            "numofsample", "payload_bytes",
            "acqStatus", "apSsid", "apRssi", "piezotempr", "mcutempr",
        ]
        ultra_common = [
            "packet_no", "received_at", "source", "dvicMacAddr", "gwMacAddr",
            "sensor_type", "axis", "seq", "tick", "batteryRmin", "samplerate",
            "numofsample", "payload_bytes",
            "acqStatus", "apSsid", "apRssi", "mcutempr", "Rev",
        ]
        vibe_hex_header = vibe_common + ["sensorData_bytes", "sensorData_hex"]
        vibe_dec_header = vibe_common + ["decoded_sample_count", "decoded_samples"]
        ultra_hex_header = ultra_common + ["sensorData_bytes", "sensorData_hex"]
        ultra_dec_header = ultra_common + [
            "minKhz", "intervalHz", "freq_start_kHz", "freq_end_kHz",
            "decoded_sample_count", "decoded_samples",
        ]

        while not self._stop.is_set() or not self.queue.empty():
            try:
                item = self.queue.get(timeout=0.2)
            except queue.Empty:
                continue
            try:
                if item.get("_reset") or item.get("_close"):
                    close_all()
                    continue
                session = item.get("_session_dir") or self.session_dir
                if session is None:
                    continue
                session = Path(session)
                session.mkdir(parents=True, exist_ok=True)
                kind = str(item.get("kind") or "")
                device = safe_filename(item["device"])
                kind_safe = safe_filename(kind)
                pno = packet_number(item)
                sensor_data = str(item.get("sensor_data") or "")

                if kind == "ULTRASONIC":
                    base = [
                        pno, item["received_at"], "MQTT", item["device"], item.get("gw", ""),
                        "ULTRASONIC", "H", item.get("seq", ""), item.get("tick", ""), item.get("battery", ""),
                        "", "320", item.get("payload_bytes", 0),
                        item.get("acq_status", ""), item.get("ap_ssid", ""), item.get("ap_rssi", ""),
                        item.get("mcu_temp", ""), item.get("rev", ""),
                    ]
                    hex_writer, hex_file = writer_for(session / f"{device}_ULTRASONIC_sensorData_hex.csv", ultra_hex_header)
                    hex_writer.writerow(base + [len(sensor_data) // 2, sensor_data])
                    hex_file.flush()

                    row_writer, row_file = writer_for(session / f"{device}_ULTRASONIC_decoded_samples.csv", ultra_dec_header)
                    meta = item["meta"]
                    text = ",".join(format(float(v), ".9g") for v in item["decoded"])
                    row_writer.writerow(base + [
                        meta["minKhz"], meta["intervalHz"],
                        f"{meta['freq_start_khz']:.9g}", f"{meta['freq_end_khz']:.9g}",
                        len(item["decoded"]), text,
                    ])
                    row_file.flush()
                else:
                    base = [
                        pno, item["received_at"], "MQTT", item["device"], item.get("gw", ""),
                        kind, item.get("axis", ""), item.get("seq", ""), item.get("tick", ""), item.get("battery", ""),
                        item.get("sample_rate", ""), item.get("num_samples", ""), item.get("payload_bytes", 0),
                        item.get("acq_status", ""), item.get("ap_ssid", ""), item.get("ap_rssi", ""),
                        item.get("piezo_temp", ""), item.get("mcu_temp", ""),
                    ]
                    hex_writer, hex_file = writer_for(session / f"{device}_{kind_safe}_sensorData_hex.csv", vibe_hex_header)
                    hex_writer.writerow(base + [len(sensor_data) // 2, sensor_data])
                    hex_file.flush()

                    if item.get("protocol_valid", True):
                        row_writer, row_file = writer_for(
                            session / f"{device}_{kind_safe}_decoded_samples.csv", vibe_dec_header
                        )
                        text = ",".join(str(int(v)) for v in item["decoded"])
                        row_writer.writerow(base + [len(item["decoded"]), text])
                        row_file.flush()

                self.saved += 1
            except Exception as exc:
                self.errors += 1
                close_all()
                self._log_error(f"CSV 쓰기 실패: {exc}")
            finally:
                self.queue.task_done()
        close_all()
