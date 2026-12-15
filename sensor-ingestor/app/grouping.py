"""ADXL X/Y/Z 세트 묶기 (web_db/src/grouping.py MariaDB 이식)."""

from __future__ import annotations

from typing import Any


def seq_low(seq: Any) -> int | None:
    """seq 문자열의 하위 4비트. 해석할 수 없으면 None."""
    if isinstance(seq, bool):
        return None
    if isinstance(seq, int):
        return seq & 15 if seq >= 0 else None
    text = str(seq or "").strip()
    if not text:
        return None
    if text.lower().startswith("0x"):
        text = text[2:]
    try:
        return int(text, 16) & 15
    except ValueError:
        return None


def continues_set(last_axis: str | None, last_low: int | None, axis: str | None, low: int | None) -> bool:
    """직전 축 다음 순서(X -> Y -> Z)로 seq 하위 4비트가 축 차이만큼 이어지면 같은 세트."""
    if last_axis not in ("X", "Y", "Z") or axis not in ("X", "Y", "Z"):
        return False
    if last_low is None or low is None:
        return False
    prev = ("X", "Y", "Z").index(last_axis)
    idx = ("X", "Y", "Z").index(axis)
    if idx <= prev:
        return False
    return ((last_low + (idx - prev)) & 15) == low


def assign_set_mariadb(cursor: Any, mac: str, seq: str, sensor_type: str, axis: str) -> tuple[str, int]:
    """실시간 패킷(source='')의 set_key와 set_no를 결정한다. 단일 쓰기 스레드 트랜잭션 안에서 호출."""
    if sensor_type != "ADXL":
        cursor.execute(
            "SELECT set_no FROM packet "
            "WHERE mac = %s AND sensor_type = %s AND source = '' "
            "ORDER BY id DESC LIMIT 1",
            (mac, sensor_type),
        )
        row = cursor.fetchone()
        number = (int(row["set_no"] or 0) if row is not None else 0) + 1
        return f"{sensor_type}|{mac}|{number}", number

    cursor.execute(
        "SELECT set_no, axis, seq FROM packet "
        "WHERE mac = %s AND sensor_type = 'ADXL' AND source = '' "
        "ORDER BY id DESC LIMIT 1",
        (mac,),
    )
    latest = cursor.fetchone()
    low = seq_low(seq)
    if latest is not None and continues_set(latest["axis"], seq_low(latest["seq"]), axis, low):
        number = int(latest["set_no"] or 0)
        return f"ADXL|{mac}|{number}", number
    number = (int(latest["set_no"] or 0) + 1) if latest is not None else 1
    return f"ADXL|{mac}|{number}", number
