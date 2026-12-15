"""누적 CSV(/data/csv) -> MariaDB packet 일괄 가져오기 (단일 쓰기 큐 경유 · dedup_key 중복 차단)."""

from __future__ import annotations

import csv
import hashlib
import heapq
import threading
import time
from pathlib import Path
from typing import Any, Callable, Iterator

import numpy as np

from app.config import format_dt_ms
from app.db_writer import DbWriter
from app.decode import (
    decode_piezo_samples,
    decode_ultrasonic_samples,
    decode_vibration_samples,
    inspect_vibration_protocol,
    normalize_mac,
)
from app.grouping import continues_set, seq_low

csv.field_size_limit(2**31 - 1)

CHUNK_BYTES = 1_000_000
CHUNK = 200
SUFFIX = "_sensordata_hex.csv"
AXIS_ORDER = {"X": 0, "Y": 1, "Z": 2}


def find_files(folder: Path) -> dict[Path, list[Path]]:
    found: dict[Path, list[Path]] = {}
    root = Path(folder)
    if not root.exists():
        return {}
    for path in root.rglob("*"):
        if path.is_file() and path.name.lower().endswith(SUFFIX):
            found.setdefault(path.parent, []).append(path)
    return {parent: sorted(found[parent], key=lambda p: p.name.lower()) for parent in sorted(found, key=str)}


def scan(folder: Path) -> dict[str, Any]:
    files = find_files(folder)
    paths = [path for group in files.values() for path in group]
    return {
        "files": len(paths),
        "folders": len(files),
        "mb": round(sum(path.stat().st_size for path in paths) / 1e6, 1),
    }


def _file_hash(path: Path) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as fp:
        for chunk in iter(lambda: fp.read(65536), b""):
            h.update(chunk)
    return h.hexdigest()[:24]


def _read_stream(path: Path, index: int, sizes: list[int]) -> Iterator[tuple[tuple[str, int, int, int], str, int, dict[str, str]]]:
    fhash = _file_hash(path)
    with open(path, encoding="utf-8-sig", newline="") as handle:
        for lineno, row in enumerate(csv.DictReader(handle), 1):
            sizes[0] += len(row.get("sensorData_hex") or "") + 200
            kind = str(row.get("sensor_type") or "")
            axis = kind.split("-")[-1] if kind.startswith("ADXL-") else ""
            yield (str(row.get("received_at") or ""), AXIS_ORDER.get(axis, 9), index, lineno), fhash, lineno, row


def csv_row_to_item(row: dict[str, Any], csv_file_hash: str = "", csv_lineno: int = 0) -> dict[str, Any]:
    """CSV 한 줄 -> DbWriter가 받는 item. 실시간 수신과 동일한 디코드/프로토콜 점검 적용."""
    kind = str(row.get("sensor_type") or "").strip().upper()
    sensor_hex = "".join(str(row.get("sensorData_hex") or "").split())
    count = row.get("numofsample") or None
    meta = None
    new_protocol = False
    if kind != "ULTRASONIC" and str(row.get("acqStatus") or "").strip():
        new_protocol, warnings = inspect_vibration_protocol(
            {
                "acqStatus": row.get("acqStatus"),
                "numofsample": row.get("numofsample"),
                "sensorData": sensor_hex,
            }
        )
        if warnings:
            raise ValueError("프로토콜 점검: " + "; ".join(warnings))

    if kind == "ULTRASONIC":
        samples, _freq, meta = decode_ultrasonic_samples(sensor_hex)
        decoded = np.asarray(samples, dtype=np.float64)
        axis = "H"
    elif kind == "PIEZO":
        decoded = decode_piezo_samples(sensor_hex, count, new_protocol=new_protocol)
        axis = str(row.get("axis") or "PIEZO").strip().upper()
    elif kind.startswith("ADXL-"):
        decoded = decode_vibration_samples(sensor_hex, count)
        axis = kind.split("-")[-1]
    else:
        raise ValueError(f"모르는 sensor_type {kind!r}")

    if len(decoded) == 0:
        raise ValueError("샘플 0개")

    mac = normalize_mac(row.get("dvicMacAddr"))
    received_at = str(row.get("received_at") or "").strip()
    if not mac or not received_at:
        raise ValueError("MAC 또는 수신 시각이 비어 있음")

    return {
        "device": mac,
        "kind": kind,
        "axis": axis,
        "seq": str(row.get("seq") or "").strip(),
        "tick": str(row.get("tick") or "").strip(),
        "battery": str(row.get("batteryRmin") or "").strip(),
        "gw": normalize_mac(row.get("gwMacAddr")),
        "sample_rate": row.get("samplerate") or "",
        "num_samples": row.get("numofsample") or "",
        "payload_bytes": row.get("payload_bytes") or "",
        "acq_status": str(row.get("acqStatus") or "").strip(),
        "ap_ssid": str(row.get("apSsid") or "").strip(),
        "ap_rssi": str(row.get("apRssi") or "").strip(),
        "mcu_temp": str(row.get("mcutempr") or "").strip(),
        "rev": str(row.get("Rev") or "").strip(),
        "sensor_data": sensor_hex,
        "meta": meta,
        "received_at": received_at,
        "source": "csv",
        "csv_file_hash": csv_file_hash,
        "csv_lineno": csv_lineno,
    }


class _Grouper:
    def __init__(self) -> None:
        self.open: dict[str, tuple[list[dict[str, Any]], str, int | None]] = {}
        self.ready: list[list[dict[str, Any]]] = []
        self.count = 0
        self.bytes = 0

    def add(self, item: dict[str, Any]) -> None:
        if not str(item["kind"]).startswith("ADXL-"):
            self._close_group([item])
            return
        mac, axis, low = item["device"], item["axis"], seq_low(item["seq"])
        current = self.open.get(mac)
        if current and continues_set(current[1], current[2], axis, low):
            current[0].append(item)
            self.open[mac] = (current[0], axis, low)
            return
        if current:
            self._close_group(current[0])
        self.open[mac] = ([item], axis, low)

    def close_all(self) -> None:
        for group, _axis, _low in self.open.values():
            self._close_group(group)
        self.open.clear()

    def _close_group(self, group: list[dict[str, Any]]) -> None:
        self.ready.append(group)
        self.count += len(group)
        self.bytes += sum(len(item["sensor_data"]) for item in group)

    def take(self) -> list[list[dict[str, Any]]]:
        groups, self.ready, self.count, self.bytes = self.ready, [], 0, 0
        return groups


def import_folder(
    db_writer: DbWriter,
    folder: Path,
    progress: Callable[[int, int, str, int], None] | None = None,
    log_limit: int = 20,
) -> dict[str, Any]:
    files = find_files(folder)
    total_bytes = sum(path.stat().st_size for group in files.values() for path in group) or 1
    sizes = [0]
    result: dict[str, Any] = {
        "folders": len(files),
        "files": sum(len(group) for group in files.values()),
        "rows": 0,
        "saved": 0,
        "duplicates": 0,
        "rejected": 0,
        "skipped": 0,
        "skipped_examples": [],
        "by_type": {},
        "first_at": "",
        "last_at": "",
        "max_lock_ms": 0.0,
        "chunks": 0,
    }

    def flush(grouper: _Grouper) -> None:
        groups = grouper.take()
        if not groups:
            return
        done = db_writer.submit_csv_batch(groups)
        result["saved"] += done["saved"]
        result["duplicates"] += done["duplicates"]
        result["rejected"] += done.get("rejected", 0)
        result["max_lock_ms"] = max(result["max_lock_ms"], done["lock_ms"])
        result["chunks"] += 1
        time.sleep(0.005)

    for number, (parent, paths) in enumerate(files.items(), 1):
        grouper = _Grouper()
        streams = [_read_stream(path, index, sizes) for index, path in enumerate(paths)]
        for _key, fhash, lineno, row in heapq.merge(*streams, key=lambda pair: pair[0]):
            result["rows"] += 1
            try:
                item = csv_row_to_item(row, csv_file_hash=fhash, csv_lineno=lineno)
            except Exception as exc:
                result["skipped"] += 1
                if len(result["skipped_examples"]) < log_limit:
                    result["skipped_examples"].append(f"{parent.name} line={lineno}: {exc}")
                continue
            kind = "ADXL" if item["kind"].startswith("ADXL-") else item["kind"]
            result["by_type"][kind] = result["by_type"].get(kind, 0) + 1
            when = item["received_at"]
            result["first_at"] = min(result["first_at"] or when, when)
            result["last_at"] = max(result["last_at"], when)
            grouper.add(item)
            if grouper.count >= CHUNK or grouper.bytes >= CHUNK_BYTES:
                flush(grouper)
                if progress:
                    progress(min(sizes[0], total_bytes), total_bytes, parent.name, number)
        grouper.close_all()
        flush(grouper)
        if progress:
            progress(min(sizes[0], total_bytes), total_bytes, parent.name, number)
    return result


class CsvImportJob:
    """백그라운드 CSV 가져오기 작업 (단일 실행)."""

    def __init__(self, db_writer: DbWriter, default_folder: Path) -> None:
        self.db_writer = db_writer
        self.default_folder = Path(default_folder)
        self._lock = threading.Lock()
        self._thread: threading.Thread | None = None
        self._state: dict[str, Any] = {
            "running": False,
            "phase": "",
            "done": 0,
            "total": 0,
            "result": None,
            "error": "",
            "started_at": "",
            "finished_at": "",
        }

    def state(self) -> dict[str, Any]:
        with self._lock:
            out = dict(self._state)
        out["scan"] = scan(self.default_folder)
        return out

    def _set(self, **values: Any) -> None:
        with self._lock:
            self._state.update(values)

    def start(self, folder: Path | None = None) -> bool:
        target = Path(folder) if folder is not None else self.default_folder
        with self._lock:
            if self._state["running"]:
                return False
            self._state = {
                "running": True,
                "phase": "CSV 찾는 중",
                "done": 0,
                "total": 0,
                "result": None,
                "error": "",
                "started_at": format_dt_ms(),
                "finished_at": "",
            }
        self._thread = threading.Thread(target=self._run, args=(target,), name="csv-import", daemon=True)
        self._thread.start()
        return True

    def _run(self, folder: Path) -> None:
        began = time.monotonic()
        try:
            folders = len(find_files(folder))

            def progress(done: int, total: int, name: str, number: int) -> None:
                self._set(done=done, total=total, phase=f"가져오는 중 ({number}/{folders} 폴더, {name})")

            result = import_folder(self.db_writer, folder, progress=progress)
            result["seconds"] = round(time.monotonic() - began, 1)
            result["max_lock_ms"] = round(result["max_lock_ms"], 1)
            if result["saved"]:
                result["message"] = f"{result['saved']}개 패킷을 DB에 넣었습니다."
            elif result["rows"]:
                result["message"] = "새로 넣을 패킷이 없습니다(모두 이미 DB에 있음)."
            else:
                result["message"] = "가져올 CSV 줄을 찾지 못했습니다."
            self._set(running=False, phase="완료", result=result, finished_at=format_dt_ms())
        except Exception as exc:
            self._set(running=False, phase="실패", error=str(exc), finished_at=format_dt_ms())
