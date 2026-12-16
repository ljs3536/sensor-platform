"""ADXL 3축(X/Y/Z) 다중 패킷 세트 묶기 및 `set_key`/`set_no` 할당 모듈 (`web_db/src/grouping.py` MariaDB 이식).

역할 및 책임:
- 센서 패킷 `seq` 하위 4비트(0~15 순환 프레임 카운터)를 해석해 ADXL X -> Y -> Z 축이
  동일 측정 세트로 연속되는지 판별한다.
- 단일 DB 쓰기 트랜잭션 내에서 MariaDB `packet` 테이블의 직전 레코드를 조회해
  실시간 패킷(`source=''`)의 `set_key`와 `set_no`를 결정한다.

주요 연동 대상:
- MariaDB `packet` 테이블(커서 경유), `app.db_writer`, `app.csv_writer`, `app.csv_importer`.
"""

from __future__ import annotations

from typing import Any


def seq_low(seq: Any) -> int | None:
    """`seq` 값(정수 또는 HEX 문자열)에서 하위 4비트(0~15 프레임 번호)를 추출한다.

    Args:
        seq: 패킷 `seq` 값(예: `'1A'`, `'0x1A'`, `26`).

    Returns:
        0~15 범위의 하위 4비트 정수. 해석할 수 없거나 음수/bool이면 None.
    """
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
    """ADXL 새 패킷이 직전 패킷과 동일한 3축(X -> Y -> Z) 측정 세트에 속하는지 판별한다.

    중간 축이 유실된 경우(예: X -> Z)라도 축 간격(2)만큼 `seq` 하위 4비트가 모듈로 16으로
    증가했으면 동일 세트로 묶는다.

    Args:
        last_axis: 직전 패킷의 축(`'X'`, `'Y'`, `'Z'`).
        last_low: 직전 패킷 `seq` 하위 4비트(0~15).
        axis: 현재 패킷의 축.
        low: 현재 패킷 `seq` 하위 4비트(0~15).

    Returns:
        같은 ADXL 측정 세트로 이어지면 True, 새 세트를 시작해야 하면 False.
    """
    if last_axis not in ("X", "Y", "Z") or axis not in ("X", "Y", "Z"):
        return False
    if last_low is None or low is None:
        return False
    prev = ("X", "Y", "Z").index(last_axis)
    idx = ("X", "Y", "Z").index(axis)
    # 축 순서가 역행하거나 동일 축이 반복되면 새 측정 세트로 간주
    if idx <= prev:
        return False
    # 4비트 순환 카운터(0~15) 기준으로 축 인덱스 차이만큼 증가했는지 확인
    return ((last_low + (idx - prev)) & 15) == low


def assign_set_mariadb(cursor: Any, mac: str, seq: str, sensor_type: str, axis: str) -> tuple[str, int]:
    """실시간 패킷(`source=''`)의 `set_key`와 `set_no`를 MariaDB 직전 이력 기준으로 결정한다.

    반드시 `DbWriter` 단일 쓰기 스레드의 트랜잭션 안에서 호출되어야 경합 없이 순번이 보장된다.

    Args:
        cursor: 활성 MariaDB DictCursor 객체.
        mac: 정규화된 장치 MAC 주소.
        seq: 현재 패킷의 `seq` 문자열.
        sensor_type: 센서 종류(`'PIEZO'`, `'ADXL'`, `'ULTRASONIC'`).
        axis: 현재 패킷의 축(`'PIEZO'`, `'X'`, `'Y'`, `'Z'`, `'H'`).

    Returns:
        `(set_key, set_no)` 튜플(예: `('ADXL|AABBCCDDEEFF|12', 12)`).

    Side Effects:
        MariaDB `packet` 테이블에서 해당 MAC의 최신 레코드를 1건 조회(SELECT)한다.
    """
    # PIEZO·ULTRASONIC은 단일 패킷이 곧 1세트이므로 항상 직전 set_no + 1 부여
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

    # ADXL은 직전 레코드의 axis·seq와 연속성을 비교해 같은 set_no 재사용 여부 결정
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
