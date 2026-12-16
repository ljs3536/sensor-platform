"""누적 CSV(`/data/csv`) -> MariaDB `packet` 일괄 가져오기 모듈 (단일 쓰기 큐 경유 · `dedup_key` 중복 차단).

역할 및 책임:
- `/data/csv` 하위 폴더의 `*_sensordata_hex.csv` 파일들을 탐색·스캔하고, 같은 폴더 내 여러 CSV 스트림을
  `received_at`과 축 순서(X -> Y -> Z) 기준으로 병합 정렬(`heapq.merge`)한다.
- 각 행에 실시간 수신과 동일한 프로토콜 점검 및 HEX 디코딩을 적용한 뒤, ADXL X/Y/Z 세트로 묶어
  일정 청크(200행 또는 1MB) 단위로 `DbWriter.submit_csv_batch()`에 제출한다.
- `CsvImportJob`을 통해 내부 HTTP API에서 단일 백그라운드 가져오기 작업의 실행 및 진행률 조회를 지원한다.

주요 연동 대상:
- 로컬 파일 스토리지(`/data/csv`), `app.db_writer`(단일 쓰기 큐), `app.decode`(프로토콜 점검·디코드),
  `app.grouping`(ADXL 3축 그루핑), `app.config`(KST 시각), `app.main`(내부 API).
"""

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

# 대용량 sensorData_hex 필드가 CSV 기본 한도(128KB)를 넘을 수 있으므로 32비트 최대치로 확장
csv.field_size_limit(2**31 - 1)

# DB 락 점유 시간을 짧게 유지하기 위한 청크 플러시 임계값(바이트 / 행 수)
CHUNK_BYTES = 1_000_000
CHUNK = 200
SUFFIX = "_sensordata_hex.csv"
AXIS_ORDER = {"X": 0, "Y": 1, "Z": 2}


def find_files(folder: Path) -> dict[Path, list[Path]]:
    """지정 폴더 하위에서 `*_sensordata_hex.csv` 파일을 재귀 탐색해 부모 폴더별로 정렬·그룹화한다.

    Args:
        folder: 탐색 시작 루트 디렉터리.

    Returns:
        `{부모폴더_Path: [파일_Path, ...]}` 형태의 정렬된 dict. 폴더가 없으면 빈 dict.
    """
    found: dict[Path, list[Path]] = {}
    root = Path(folder)
    if not root.exists():
        return {}
    for path in root.rglob("*"):
        if path.is_file() and path.name.lower().endswith(SUFFIX):
            found.setdefault(path.parent, []).append(path)
    return {parent: sorted(found[parent], key=lambda p: p.name.lower()) for parent in sorted(found, key=str)}


def scan(folder: Path) -> dict[str, Any]:
    """가져오기 대상 폴더의 CSV 파일 수, 폴더 수, 총 용량(MB)을 빠르게 집계한다.

    Args:
        folder: 스캔할 CSV 루트 디렉터리.

    Returns:
        `{"files": int, "folders": int, "mb": float}` 요약 dict.
    """
    files = find_files(folder)
    paths = [path for group in files.values() for path in group]
    return {
        "files": len(paths),
        "folders": len(files),
        "mb": round(sum(path.stat().st_size for path in paths) / 1e6, 1),
    }


def _file_hash(path: Path) -> str:
    """tick·seq 없는 구형 CSV의 폴백 `dedup_key` 생성을 위해 파일 SHA-256 앞 24자리를 계산한다."""
    h = hashlib.sha256()
    with open(path, "rb") as fp:
        for chunk in iter(lambda: fp.read(65536), b""):
            h.update(chunk)
    return h.hexdigest()[:24]


def _read_stream(path: Path, index: int, sizes: list[int]) -> Iterator[tuple[tuple[str, int, int, int], str, int, dict[str, str]]]:
    """단일 CSV 파일을 스트리밍으로 읽으며 `heapq.merge` 정렬 키와 행 데이터를 순차 생성한다.

    정렬 키는 `(received_at, AXIS_ORDER, 파일_인덱스, 행번호)`로 구성해
    여러 축 파일(`ADXL-X`, `ADXL-Y`, `ADXL-Z`)이 시간순·X->Y->Z 순으로 자연스럽게 병합되게 한다.

    Args:
        path: 읽을 CSV 파일 경로.
        index: 동일 폴더 내 파일 순번(동시각 tie-breaker).
        sizes: 진행률 계산용 누적 처리 바이트를 갱신할 1원소 리스트.

    Yields:
        `(sort_key, file_hash, lineno, row_dict)` 튜플.
    """
    fhash = _file_hash(path)
    with open(path, encoding="utf-8-sig", newline="") as handle:
        for lineno, row in enumerate(csv.DictReader(handle), 1):
            sizes[0] += len(row.get("sensorData_hex") or "") + 200
            kind = str(row.get("sensor_type") or "")
            axis = kind.split("-")[-1] if kind.startswith("ADXL-") else ""
            yield (str(row.get("received_at") or ""), AXIS_ORDER.get(axis, 9), index, lineno), fhash, lineno, row


def csv_row_to_item(row: dict[str, Any], csv_file_hash: str = "", csv_lineno: int = 0) -> dict[str, Any]:
    """CSV 1행을 검증·디코딩해 `DbWriter`가 처리할 수 있는 패킷 item dict로 변환한다.

    실시간 MQTT 수신과 동일한 진동 프로토콜 점검 및 HEX 디코딩을 적용해 손상된 행을 걸러낸다.

    Args:
        row: `csv.DictReader`에서 읽은 한 행 dict.
        csv_file_hash: 원본 CSV 파일 SHA-256 앞 24자리.
        csv_lineno: 원본 CSV 파일 내 데이터 행 번호(1부터 시작).

    Returns:
        `source='csv'`가 설정된 정규화 직전 패킷 dict.

    Raises:
        ValueError: 프로토콜 점검 실패, 알 수 없는 `sensor_type`, 디코드 오류, 샘플 0개, MAC/시각 누락 시.
    """
    kind = str(row.get("sensor_type") or "").strip().upper()
    sensor_hex = "".join(str(row.get("sensorData_hex") or "").split())
    count = row.get("numofsample") or None
    meta = None
    new_protocol = False
    # 신규 진동 프로토콜(acqStatus 존재) 행은 실시간 수신과 동일하게 상태·길이·HEX 문자 검사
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
    """CSV 가져오기 스트림에서 ADXL X/Y/Z 연속 패킷을 세트 단위로 묶어 청크 제출을 준비하는 내부 버퍼."""

    def __init__(self) -> None:
        """열린 ADXL 세트 맵(`open`)과 DB 제출 대기 완료 그룹 목록(`ready`)을 초기화한다."""
        self.open: dict[str, tuple[list[dict[str, Any]], str, int | None]] = {}
        self.ready: list[list[dict[str, Any]]] = []
        self.count = 0
        self.bytes = 0

    def add(self, item: dict[str, Any]) -> None:
        """패킷 1건을 버퍼에 추가한다. ADXL은 연속 세트면 합치고, 비연속이면 기존 세트를 닫고 새로 연다."""
        if not str(item["kind"]).startswith("ADXL-"):
            # PIEZO·ULTRASONIC은 1패킷 = 1세트로 즉시 완료 목록에 적재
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
        """폴더 처리 종료 시 열려 남아 있는 모든 ADXL 세트를 완료 목록으로 넘긴다."""
        for group, _axis, _low in self.open.values():
            self._close_group(group)
        self.open.clear()

    def _close_group(self, group: list[dict[str, Any]]) -> None:
        """완성된 1개 세트를 `ready`에 추가하고 청크 임계값 판정용 행 수·바이트 카운터를 누적한다."""
        self.ready.append(group)
        self.count += len(group)
        self.bytes += sum(len(item["sensor_data"]) for item in group)

    def take(self) -> list[list[dict[str, Any]]]:
        """지금까지 완성된 그룹 목록을 꺼내고 내부 버퍼·카운터를 초기화한다."""
        groups, self.ready, self.count, self.bytes = self.ready, [], 0, 0
        return groups


def import_folder(
    db_writer: DbWriter,
    folder: Path,
    progress: Callable[[int, int, str, int], None] | None = None,
    log_limit: int = 20,
) -> dict[str, Any]:
    """지정 폴더 하위의 모든 `*_sensordata_hex.csv` 파일을 병합·검증해 `DbWriter` 단일 큐로 일괄 적재한다.

    Args:
        db_writer: 단일 쓰기 큐 기반 `DbWriter` 인스턴스.
        folder: CSV 파일들이 위치한 루트 디렉터리.
        progress: 청크/폴더 완료 시 호출되는 진행률 콜백 `(done_bytes, total_bytes, folder_name, folder_index)`.
        log_limit: 결과에 보존할 스킵 오류 예시 최대 건수.

    Returns:
        처리된 폴더/파일/행 수, `saved`, `duplicates`, `rejected`, `skipped`, `max_lock_ms`, `chunks` 등 통계 dict.

    Side Effects:
        MariaDB `packet` 및 `device` 테이블에 CSV 패킷을 배치 삽입하고,
        실시간 패킷 쓰기를 방해하지 않도록 청크 사이에 짧은 양보 대기(5ms)를 수행한다.
    """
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
        """완성된 그룹 묶음을 `DbWriter`에 제출하고 누적 통계 갱신 후 실시간 쓰기에 5ms 양보한다."""
        groups = grouper.take()
        if not groups:
            return
        done = db_writer.submit_csv_batch(groups)
        result["saved"] += done["saved"]
        result["duplicates"] += done["duplicates"]
        result["rejected"] += done.get("rejected", 0)
        result["max_lock_ms"] = max(result["max_lock_ms"], done["lock_ms"])
        result["chunks"] += 1
        # 대량 CSV 적재 중에도 실시간 MQTT 패킷이 단일 쓰기 큐에서 기아 상태에 빠지지 않도록 양보
        time.sleep(0.005)

    for number, (parent, paths) in enumerate(files.items(), 1):
        grouper = _Grouper()
        streams = [_read_stream(path, index, sizes) for index, path in enumerate(paths)]
        # 동일 폴더 내 여러 장비/축 CSV를 수신시각 + X/Y/Z 축 순으로 메모리 효율적 k-way 병합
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
    """내부 API 요청으로 트리거되는 백그라운드 CSV 일괄 가져오기 단일 실행 관리자."""

    def __init__(self, db_writer: DbWriter, default_folder: Path) -> None:
        """작업 상태 잠금과 기본 대상 폴더를 초기화한다.

        Args:
            db_writer: CSV 배치를 제출할 `DbWriter`.
            default_folder: 별도 지정이 없을 때 스캔·가져오기할 기본 CSV 루트 디렉터리.
        """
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
        """현재 가져오기 작업 상태 스냅샷과 기본 CSV 폴더 스캔 요약(`scan`)을 함께 반환한다."""
        with self._lock:
            out = dict(self._state)
        out["scan"] = scan(self.default_folder)
        return out

    def _set(self, **values: Any) -> None:
        """스레드 안전하게 내부 상태 딕셔너리 필드를 갱신한다."""
        with self._lock:
            self._state.update(values)

    def start(self, folder: Path | None = None) -> bool:
        """백그라운드 CSV 가져오기 작업을 시작한다. 이미 실행 중이면 False를 반환한다.

        Args:
            folder: 가져올 대상 폴더. None이면 `self.default_folder` 사용.

        Returns:
            새 작업을 시작했으면 True, 이미 다른 작업이 실행 중이면 False.

        Side Effects:
            데몬 스레드(`csv-import`)를 생성·기동한다.
        """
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
        """백그라운드 스레드 본문: `import_folder()`를 실행하고 완료/실패 결과 메시지를 상태에 반영한다."""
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
