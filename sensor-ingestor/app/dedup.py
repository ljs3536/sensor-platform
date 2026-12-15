"""packet.dedup_key 생성 규칙 (통합-DB-DDL-설계서 규칙 10 · 보완사항 2.3/2.4).

- 실시간 / 스풀 패킷:
    mac|sensor_type|axis|<bucket>|tick|seq  (기본 bucket = KST YYYYMMDD)
    단, tick과 seq가 모두 비어 있으면 수신시각+HEX 해시로 폴백해 오판 중복을 막는다.
- CSV 가져오기(source='csv'):
    행에 tick과 seq가 모두 있으면 실시간과 **동일한 키**를 사용해 ingestor가 남긴 CSV 재가져오기 중복을 차단한다.
    없을 때만 csv|<file_hash>|<lineno> 를 사용한다.
"""

from __future__ import annotations

import hashlib

from app.config import kst_date_bucket, normalize_received_at
from app.decode import normalize_mac


def _clean_token(value: str | int | None) -> str:
    """ascii_bin dedup_key 안전 문자열 (파이프/공백 제거)."""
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
    norm_mac = normalize_mac(mac)
    norm_type = str(sensor_type or "").strip().upper()
    norm_axis = str(axis or "").strip().upper()
    norm_tick = _clean_token(tick)
    norm_seq = _clean_token(seq)

    if source == "csv":
        if norm_tick and norm_seq:
            bucket = kst_date_bucket(received_at, mode=bucket_mode)
            key = f"{norm_mac}|{norm_type}|{norm_axis}|{bucket}|{norm_tick}|{norm_seq}"
        else:
            key = f"csv|{csv_file_hash[:24]}|{int(csv_lineno)}"
        return key[:160]

    if norm_tick or norm_seq:
        bucket = kst_date_bucket(received_at, mode=bucket_mode)
        key = f"{norm_mac}|{norm_type}|{norm_axis}|{bucket}|{norm_tick}|{norm_seq}"
        return key[:160]

    # tick·seq 둘 다 없는 비표준 패킷: 수신 시각 + HEX 다이제스트로 고유 키 생성
    norm_time = normalize_received_at(received_at).replace(" ", "T")
    digest = hashlib.sha256(f"{norm_mac}|{norm_time}|{sensor_data_hex}".encode("ascii", errors="ignore")).hexdigest()[:16]
    return f"{norm_mac}|{norm_type}|{norm_axis}|nt|{norm_time}|{digest}"[:160]
