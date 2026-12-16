"""통합 실시간 CSV 백업 기록기 모듈: 진동(PIEZO·ADXL-X/Y/Z) + 초음파(ULTRASONIC) HEX 및 decoded CSV 저장.

역할 및 책임:
- MQTT 수신 스레드를 디스크 I/O로 차단하지 않도록 전용 백그라운드 데몬 스레드와 인메모리 큐를 두고,
  세션 디렉터리(`CSV_DIR/YYYYMMDD_HHMMSS`) 하위에 장비·센서별 원본 HEX CSV와 디코딩 샘플 CSV를 비동기 기록한다.
- ADXL 3축(X/Y/Z) 패킷은 `grouping.continues_set()`으로 동일 세트 번호(`packet_no`)를 공유하게 묶고,
  신규 프로토콜 경고 패킷은 디코딩 CSV를 생략하고 원본 HEX CSV만 보존한다.
- 기존 `web_db/src/save_csv.py`와 `web_ultrasonic/src/save_csv.py`의 열 이름·규칙을 통합 호환한다.

주요 연동 대상:
- 로컬 파일 스토리지(`/data/csv`), `app.config`(KST), `app.decode`(파일명 정제),
  `app.grouping`(ADXL 세트 번호), `app.ingestor_service`, `app.main`.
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
    """수신 패킷을 `CSV_DIR/YYYYMMDD_HHMMSS` 아래에 HEX CSV와 decoded CSV로 비동기 분리 기록한다."""

    def __init__(self, csv_dir: Path, maxsize: int = 4000) -> None:
        """CSV 루트 디렉터리를 준비하고 전용 백그라운드 기록 스레드를 시작한다.

        Args:
            csv_dir: 세션 폴더들이 생성될 최상위 CSV 디렉터리.
            maxsize: 비동기 기록 큐의 최대 대기 패킷 수.

        Side Effects:
            `csv_dir` 디렉터리를 생성하고 데몬 스레드(`csv-writer`)를 기동한다.
        """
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
        """현재 KST 시각(`YYYYMMDD_HHMMSS`) 이름으로 새 CSV 세션 디렉터리를 열고 카운터를 초기화한다.

        Returns:
            생성된 세션 디렉터리 `Path`.

        Side Effects:
            세션 디렉터리를 생성하고 워커 큐에 `_reset` 제어 메시지를 넣어 기존 파일 핸들을 닫는다.
        """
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
        """현재 CSV 세션을 종료하고 워커 스레드에 열린 파일 핸들 닫기(`_close`)를 요청한다."""
        self.session_dir = None
        try:
            self.queue.put_nowait({"_close": True})
        except queue.Full:
            pass

    def shutdown(self, timeout: float = 5.0) -> None:
        """종료 시 큐에 남은 패킷을 모두 기록한 뒤 파일 핸들을 닫고 워커 스레드를 정지한다.

        Args:
            timeout: 워커 스레드 종료 대기 최대 시간(초).
        """
        self.close_session()
        self._stop.set()
        self._thread.join(timeout=timeout)

    def submit(self, item: dict[str, Any]) -> None:
        """수신 패킷을 비동기 CSV 기록 큐에 논블로킹으로 제출한다.

        MQTT 수신 콜백이 지연되지 않도록 큐 포화 시에는 예외 대신 오류 카운트만 증가시키고 건너뛴다.

        Args:
            item: `IngestorService._submit_outputs()`가 구성한 패킷 dict.
        """
        session = self.session_dir
        if self.enabled and session is not None:
            # 세션 전환 직전에 들어온 패킷이 새 세션 폴더로 섞이지 않도록 제출 시점의 session_dir 고정
            payload = dict(item, _session_dir=session)
            try:
                self.queue.put_nowait(payload)
            except queue.Full:
                self.errors += 1
                self._log_error("CSV 기록 큐가 가득 차 패킷을 건너뛰었습니다")

    def _log_error(self, message: str) -> None:
        """반복적인 디스크/큐 오류 로그 폭주를 막기 위해 30초 간격으로 stderr에 오류를 출력한다."""
        now = time.monotonic()
        if now - self._last_err_log >= 30.0:
            self._last_err_log = now
            print(f"[CsvWriter] {message}", file=sys.stderr, flush=True)

    def _loop(self) -> None:
        """전용 워커 스레드 메인 루프: 큐에서 패킷을 꺼내 장비·센서별 HEX/decoded CSV에 기록한다."""
        files: dict[str, Any] = {}
        writers: dict[str, Any] = {}
        counters: dict[tuple[str, str], int] = {}
        # ADXL 장치별 직전 (axis, seq_low, packet_no) 추적 맵
        adxl_last: dict[str, tuple[str, int | None, int]] = {}

        def packet_number(item: dict[str, Any]) -> int:
            """장비·센서별 `packet_no`를 산출한다(ADXL X/Y/Z 연속 세트는 동일 번호 공유)."""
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
            """대상 CSV 파일 핸들과 `csv.writer`를 지연 오픈·캐시하고, 신규 파일이면 UTF-8 BOM 헤더를 기록한다."""
            key = str(path)
            if key not in files:
                is_new = not path.exists() or path.stat().st_size == 0
                # 엑셀(Windows)에서 한글/메타 열이 깨지지 않도록 utf-8-sig(BOM) 사용
                handle = path.open("a", newline="", encoding="utf-8-sig")
                files[key] = handle
                writers[key] = csv.writer(handle)
                if is_new:
                    writers[key].writerow(header)
                    handle.flush()
            return writers[key], files[key]

        def close_all() -> None:
            """열려 있는 모든 CSV 파일 핸들을 flush·close하고 세션 내부 캐시/카운터를 비운다."""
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

        # stop 이벤트가 켜져도 큐에 남아 있는 패킷은 끝까지 드레인 후 종료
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
                    # 초음파 패킷: 원본 HEX CSV와 주파수 메타 포함 decoded CSV 2종 동시 기록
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
                    # 진동(PIEZO·ADXL) 패킷: 원본 HEX CSV는 프로토콜 경고 여부와 무관하게 항상 보존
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

                    # 프로토콜 검증을 통과한 정상 진동 패킷만 디코딩 샘플 CSV 기록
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
