"""MariaDB `packet.dedup_key` 생성 규칙 모듈 (통합-DB-DDL-설계서 규칙 10 · 보완사항 2.3/2.4).

역할 및 책임:
- 실시간 MQTT 수신, 디스크 스풀 재적재, CSV 일괄 가져오기 경로에서 동일 패킷에 대해
  결정론적인 중복 제거 키(`dedup_key`, 최대 160자 `ascii_bin`)를 생성한다.
- 실시간 / 스풀 패킷:
    `mac|sensor_type|axis|<bucket>|tick|seq` (기본 bucket = KST `YYYYMMDD`)
    `tick`이 없고 `seq`만 있으면(진동 센서) `mac|sensor_type|axis|<YYYYMMDDHHMM>||seq|<HEX 해시 16자>`.
    진동 `seq`는 하위 4비트만 순환해 하루 16건이면 값이 되풀이되므로, 날짜와 `seq`만으로는
    17번째부터 서로 다른 정상 패킷이 중복으로 버려진다. 내용과 수신 분까지 같을 때만(QoS1 재전송) 중복으로 본다.
    단, `tick`과 `seq`가 모두 비어 있으면 수신시각 + HEX SHA-256 해시 폴백으로 오판 중복을 막는다.
- CSV 가져오기(`source='csv'`):
    행에 `tick`과 `seq`가 모두 있으면 실시간과 **동일한 키**를 사용해 ingestor가 남긴 CSV 재가져오기 중복을 차단한다.
    없을 때만 `csv|<file_hash>|<lineno>`를 사용한다.

주요 연동 대상:
- `app.config`(KST 버킷 및 시각 정규화), `app.decode`(MAC 정규화), `app.db_writer`(패킷 정규화 시 호출).
"""

from __future__ import annotations

import hashlib

from app.config import kst_date_bucket, normalize_received_at
from app.decode import normalize_mac


def _clean_token(value: str | int | None) -> str:
    """`ascii_bin` 기반 `dedup_key` 구분자 충돌을 막기 위해 파이프(`|`)와 공백을 정제한다.

    Args:
        value: 정제할 토큰 값(`tick` 또는 `seq`).

    Returns:
        파이프가 밑줄(`_`)로 치환되고 공백이 제거된 문자열.
    """
    text = str(value if value is not None else "").strip()
    return text.replace("|", "_").replace(" ", "")


def build_dedup_key(
    *,
    mac: str,
    sensor_type: str,
    axis: str,
    received_at: str,
    tick: str | int | None,
    seq: str | int | None,
    sensor_data_hex: str = "",
    source: str = "",
    csv_file_hash: str = "",
    csv_lineno: int = 0,
    bucket_mode: str = "day",
) -> str:
    """패킷 메타데이터로 MariaDB `packet.dedup_key` 유니크 제약용 문자열(최대 160자)을 생성한다.

    Args:
        mac: 센서 장치 MAC 주소.
        sensor_type: 센서 종류(`PIEZO`, `ADXL`, `ULTRASONIC`).
        axis: 축 식별자(`PIEZO`, `X`, `Y`, `Z`, `H`).
        received_at: KST 수신 시각 문자열.
        tick: 센서 패킷 tick 값(없으면 None/빈 문자열).
        seq: 센서 패킷 seq 값(없으면 None/빈 문자열).
        sensor_data_hex: 원본 HEX 페이로드(tick이 없을 때 해시에 사용).
        source: 유입 출처(`''`=실시간/스풀, `'csv'`=CSV 일괄 가져오기).
        csv_file_hash: CSV 파일 SHA-256 앞 24자리(CSV 폴백 키 구성용).
        csv_lineno: CSV 파일 내 데이터 행 번호(1부터 시작).
        bucket_mode: tick이 있는 패킷의 KST 버킷 단위(`day`/`hour`/`minute`).

    Returns:
        최대 160자로 절단된 중복 방지 키 문자열.
    """
    norm_mac = normalize_mac(mac)
    norm_type = str(sensor_type or "").strip().upper()
    norm_axis = str(axis or "").strip().upper()
    norm_tick = _clean_token(tick)
    norm_seq = _clean_token(seq)

    # CSV 가져오기 경로: tick·seq가 모두 존재하면 실시간과 동일한 키를 사용해 재가져오기 중복을 원천 차단
    if source == "csv":
        if norm_tick and norm_seq:
            bucket = kst_date_bucket(received_at, mode=bucket_mode)
            key = f"{norm_mac}|{norm_type}|{norm_axis}|{bucket}|{norm_tick}|{norm_seq}"
        else:
            # tick 또는 seq가 빠진 과거 CSV는 파일 해시+줄번호로 파일 단위 재실행 중복만 차단
            key = f"csv|{csv_file_hash[:24]}|{int(csv_lineno)}"
        return key[:160]

    # 실시간/스풀 경로: tick이 있으면 KST 날짜 버킷 기반 표준 키 사용
    if norm_tick:
        bucket = kst_date_bucket(received_at, mode=bucket_mode)
        key = f"{norm_mac}|{norm_type}|{norm_axis}|{bucket}|{norm_tick}|{norm_seq}"
        return key[:160]

    # tick 없이 seq만 있는 진동 패킷: seq가 16건마다 되풀이되므로 수신 분 + 내용 해시로 구분
    if norm_seq:
        bucket = kst_date_bucket(received_at, mode="minute")
        digest = hashlib.sha256(sensor_data_hex.upper().encode("ascii", errors="ignore")).hexdigest()[:16]
        return f"{norm_mac}|{norm_type}|{norm_axis}|{bucket}||{norm_seq}|{digest}"[:160]

    # tick·seq 둘 다 없는 비표준 패킷: 수신 시각 + HEX 다이제스트로 고유 키 생성(정상 패킷 오판 중복 방지)
    norm_time = normalize_received_at(received_at).replace(" ", "T")
    digest = hashlib.sha256(f"{norm_mac}|{norm_time}|{sensor_data_hex}".encode("ascii", errors="ignore")).hexdigest()[:16]
    return f"{norm_mac}|{norm_type}|{norm_axis}|nt|{norm_time}|{digest}"[:160]
