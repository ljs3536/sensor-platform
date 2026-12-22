"""환경 설정(Settings) 로드 및 한국 표준시(KST) 시각 정규화 유틸리티 모듈.

역할 및 책임:
- 프로세스 환경 변수에서 MariaDB, 내부 API 토큰, CSV/스풀 경로, MQTT 세션·재시도 정책 등
  불변 설정 객체(`Settings`)를 구성한다.
- 다양한 포맷의 타임스탬프를 MariaDB `DATETIME(3)` KST(+09:00) 문자열로 정규화하고,
  중복 제거(`dedup_key`)용 날짜/시간 버킷을 추출한다.

주요 연동 대상:
- OS 환경 변수(`os.getenv`), `app.db_writer`, `app.dedup`, `app.ingestor_service`, `app.main`, `app.spool`, `app.csv_writer`.
"""

from __future__ import annotations

import os
from dataclasses import dataclass
from datetime import datetime, timedelta, timezone
from pathlib import Path

# 한국 표준시(UTC+9) 고정 타임존 객체
KST = timezone(timedelta(hours=9))


def now_kst() -> datetime:
    """현재 한국 표준시(KST, +09:00) `datetime` 객체를 반환한다."""
    return datetime.now(KST)


def format_dt_ms(dt: datetime | None = None) -> str:
    """주어진 시각을 MariaDB `DATETIME(3)` 호환 KST 문자열로 포맷한다.

    Args:
        dt: 변환할 `datetime` 객체. None이면 현재 KST 시각을 사용한다.

    Returns:
        `'YYYY-MM-DD HH:MM:SS.fff'` 형식의 밀리초 단위 KST 시각 문자열.
    """
    target = dt if dt is not None else now_kst()
    # 타임존 정보가 있는 aware datetime은 KST(+09:00)로 일관 변환
    if target.tzinfo is not None:
        target = target.astimezone(KST)
    return target.strftime("%Y-%m-%d %H:%M:%S.") + f"{target.microsecond // 1000:03d}"


def normalize_received_at(value: str | datetime | None) -> str:
    """다양한 ISO-8601·문자열·datetime 시각을 MariaDB `DATETIME(3)` KST 형식으로 정규화한다.

    파싱에 실패하거나 값이 비어 있으면 현재 KST 시각으로 폴백한다.

    Args:
        value: 원본 시각 문자열(예: `'2026-01-01T00:00:00Z'`), `datetime`, 또는 None.

    Returns:
        `'YYYY-MM-DD HH:MM:SS.fff'` 형식의 KST 시각 문자열.
    """
    if value is None or value == "":
        return format_dt_ms()
    if isinstance(value, datetime):
        return format_dt_ms(value)
    text = str(value).strip()
    if not text:
        return format_dt_ms()
    try:
        # 공백 구분자 및 UTC 접미사('Z')를 Python fromisoformat 호환 형태로 변환
        iso_candidate = text.replace(" ", "T")
        if iso_candidate.endswith("Z"):
            iso_candidate = iso_candidate[:-1] + "+00:00"
        parsed = datetime.fromisoformat(iso_candidate)
        return format_dt_ms(parsed)
    except ValueError:
        return format_dt_ms()


def kst_date_bucket(received_at: str, mode: str = "day") -> str:
    """`packet.dedup_key` 구성에 사용할 KST 기준 날짜/시간 버킷 문자열을 추출한다.

    Args:
        received_at: 패킷 수신 시각 문자열.
        mode: 버킷 단위(`'day'` -> `YYYYMMDD`, `'hour'` -> `YYYYMMDDHH`, `'minute'` -> `YYYYMMDDHHMM`).

    Returns:
        숫자로만 구성된 KST 버킷 키 문자열.
    """
    norm = normalize_received_at(received_at)
    digits = norm[:10].replace("-", "")  # YYYYMMDD
    m = (mode or "day").strip().lower()
    if m == "hour":
        return digits + norm[11:13]      # YYYYMMDDHH
    if m == "minute":
        return digits + norm[11:13] + norm[14:16]  # YYYYMMDDHHMM
    return digits


@dataclass(frozen=True)
class Settings:
    """sensor-ingestor 전역 환경 설정을 보관하는 불변 데이터 클래스.

    Attributes:
        db_host: MariaDB 호스트 주소.
        db_port: MariaDB 접속 포트.
        db_name: 사용할 데이터베이스 이름.
        db_user: DB 접속 계정명.
        db_password: DB 접속 비밀번호.
        internal_token: 내부 HTTP API(`X-Internal-Token`) 인증 공유 시크릿.
        csv_dir: 실시간 CSV 백업 및 CSV 가져오기 대상 루트 디렉터리.
        spool_dir: DB 장애 시 JSONL 스풀 및 quarantine 격리 디렉터리.
        dedup_bucket_mode: `dedup_key` 생성 시 적용할 KST 버킷 단위(`day`/`hour`/`minute`).
        spool_replay_interval_s: DB 정상 상태에서 대기 스풀 파일 재적재를 시도하는 주기(초).
        puback_deadline_s: 다중 MAC MQTT 명령 전송 시 전체 PUBACK 대기 마감 시간(초).
        auto_connect_enabled: 서비스 기동 시 DB 저장 MQTT 설정으로 자동 연결할지 여부.
        db_queue_maxsize: 단일 DB 쓰기 큐의 최대 적재 건수(초과 시 즉시 디스크 스풀 전환).
        mqtt_client_id: 브로커 영구 세션 식별용 MQTT 클라이언트 ID.
        mqtt_clean_session: False면 브로커가 재기동 공백 동안 QoS1 메시지를 보관·재전달.
        quarantine_retention_days: 격리 파일(`quarantine_YYYYMMDD.jsonl`) 보관 일수. 지나면 자동 삭제(0이면 지우지 않음).
    """
    db_host: str
    db_port: int
    db_name: str
    db_user: str
    db_password: str
    internal_token: str
    csv_dir: Path
    spool_dir: Path
    dedup_bucket_mode: str
    spool_replay_interval_s: float
    puback_deadline_s: float
    auto_connect_enabled: bool
    db_queue_maxsize: int
    # MQTT 영구 세션: 고정 client_id + clean_session=False 이면 ingestor 재기동 중 도착한 QoS1 메시지를
    # 브로커가 보관했다가 재접속 시 전달한다(재기동 공백 유실 방지). replicas=1 단일 소유 전제.
    mqtt_client_id: str = "sensor-ingestor"
    mqtt_clean_session: bool = False
    # Phase C: 실시간 모니터 이벤트를 밀어 보낼 Spring 내부 주소(비우면 푸시 안 함)
    spring_internal_url: str = ""
    # 격리 파일은 오류 기록용이다(패킷 원본은 CSV에도 남는다). 이 일수가 지난 날짜 파일은 자동 삭제(0 = 보관)
    quarantine_retention_days: int = 30

    @classmethod
    def from_env(cls) -> "Settings":
        """OS 환경 변수에서 설정값을 읽어 기본값과 병합한 `Settings` 인스턴스를 생성한다.

        Returns:
            환경 변수 기반으로 초기화된 불변 `Settings` 객체.
        """
        return cls(
            db_host=os.getenv("DB_HOST", "127.0.0.1"),
            db_port=int(os.getenv("DB_PORT", "3306")),
            db_name=os.getenv("DB_NAME", "sensor_platform"),
            db_user=os.getenv("DB_USER", "sensor_app"),
            db_password=os.getenv("DB_PASSWORD", "sensor_app_pw_change_me"),
            internal_token=os.getenv("INTERNAL_TOKEN", "dev-internal-token-change-me"),
            csv_dir=Path(os.getenv("CSV_DIR", "/data/csv")),
            spool_dir=Path(os.getenv("SPOOL_DIR", "/data/spool")),
            dedup_bucket_mode=os.getenv("DEDUP_BUCKET_MODE", "day").strip().lower() or "day",
            spool_replay_interval_s=float(os.getenv("SPOOL_REPLAY_INTERVAL_S", "2.0")),
            puback_deadline_s=float(os.getenv("PUBACK_DEADLINE_S", "15.0")),
            # '0', 'false', 'no' 외의 값은 모두 자동 연결 활성화로 취급
            auto_connect_enabled=os.getenv("AUTO_CONNECT_ENABLED", "true").strip().lower() not in ("0", "false", "no"),
            db_queue_maxsize=int(os.getenv("DB_QUEUE_MAXSIZE", "10000")),
            mqtt_client_id=os.getenv("MQTT_CLIENT_ID", "sensor-ingestor").strip() or "sensor-ingestor",
            mqtt_clean_session=os.getenv("MQTT_CLEAN_SESSION", "false").strip().lower() in ("1", "true", "yes"),
            spring_internal_url=os.getenv("SPRING_INTERNAL_URL", "").strip().rstrip("/"),
            quarantine_retention_days=max(0, int(os.getenv("QUARANTINE_RETENTION_DAYS", "30"))),
        )
