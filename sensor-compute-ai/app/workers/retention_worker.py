"""일일 `packet` 보관 기한 초과 데이터 배치 삭제 워커.

> Phase B 이후: 이 작업은 Spring(`com.sensorplatform.jobs`)이 담당한다. 이 워커는 기본 비활성이며
> 되돌림용으로만 남아 있다(`SITE_WATCH_ENABLED`/`RETENTION_ENABLED`). Phase D4에서 삭제한다.
> 판정 규칙을 바꾸면 Java도 같이 고치고 `tests/make_site_watch_golden.py`로 정답 파일을 다시 만든다.

역할 및 책임:
- 단일 워커 인스턴스(`COMPUTE_ROLE=worker|all`)에서 매일 지정 시각(기본 03:00 KST)에 1회 실행한다.
- `app_setting.retention_days.days`(초기값 180일, `0`이면 보관 삭제 비활성화) 정책을 따른다.
- 단일 테이블 `DELETE ... NOT EXISTS (ai_model_packet) ORDER BY id ASC LIMIT retention_batch_size`를
  짧은 간격(50ms)으로 반복 실행해 AI 학습에 사용된 패킷을 보호하고 MariaDB 락 경합을 최소화한다.

주요 연동 대상:
- `app.db.Database`(`app_setting`, `packet`, `ai_model_packet`), `app.config.now_kst`, `app.main`.
"""

from __future__ import annotations

import logging
import threading
import time
from typing import Any

from app.config import Settings, now_kst
from app.db import Database
from app.workers.heartbeat import Heartbeat

logger = logging.getLogger("sensor_compute_ai.retention_worker")
# Spring RetentionJob.LOCK_NAME과 같은 이름(과도기 이중 실행 방지).
LOCK_NAME = "job_retention"


class RetentionWorker:
    """보관 기한이 만료된 `packet` 레코드를 매일 배치 삭제하는 백그라운드 워커."""

    def __init__(self, settings: Settings, db: Database) -> None:
        """실행 시각·배치 크기 설정과 중복 일일 실행 방지용 날짜 상태를 초기화한다."""
        self.settings = settings
        self.db = db
        self._stop = threading.Event()
        self._thread: threading.Thread | None = None
        self._last_run_date = ""
        self.heartbeat = Heartbeat(db, "retention", 60.0, settings.compute_role, min_gap_s=300.0)

    def start(self) -> None:
        """보관 삭제 스케줄러 데몬 스레드(`worker-retention`)를 시작한다."""
        if self._thread is not None and self._thread.is_alive():
            return
        self._stop.clear()
        self._thread = threading.Thread(target=self._loop, name="worker-retention", daemon=True)
        self._thread.start()
        logger.info("RetentionWorker started (daily at %02d:00 KST)", self.settings.retention_run_hour)

    def stop(self, timeout: float = 5.0) -> None:
        """중지 이벤트를 설정하고 데몬 스레드 종료를 최대 `timeout`초 대기한다."""
        self._stop.set()
        if self._thread is not None and self._thread.is_alive():
            self._thread.join(timeout=timeout)
        self._thread = None

    def get_retention_days(self) -> int:
        """`app_setting.retention_days.days` 값을 읽어 반환한다(미설정·파싱 실패 시 기본 180일, 0은 삭제 안 함)."""
        val = self.db.get_setting("retention_days")
        if isinstance(val, dict) and "days" in val:
            try:
                return max(0, int(val["days"]))
            except (TypeError, ValueError):
                return 180
        return 180

    def run_once(self) -> dict[str, Any]:
        """만료 패킷이 소진될 때까지 `retention_batch_size` 단위로 삭제를 반복하고 통계를 반환한다."""
        days = self.get_retention_days()
        if days <= 0:
            return {"days": days, "deleted": 0, "batches": 0, "skipped": True}
        limit = self.settings.retention_batch_size
        total_deleted = 0
        batches = 0
        # 배치 크기보다 적게 삭제될 때까지 50ms 휴지 간격을 두고 반복 삭제해 DB 부하를 분산한다.
        while not self._stop.is_set():
            deleted = self.db.delete_expired_packets_batch(days, limit=limit)
            total_deleted += deleted
            batches += 1
            if deleted < limit:
                break
            time.sleep(0.05)
        if total_deleted > 0:
            logger.info("Retention batch deleted %d packets (days=%d, batches=%d)", total_deleted, days, batches)
        return {"days": days, "deleted": total_deleted, "batches": batches, "skipped": False}

    def _loop(self) -> None:
        """60초 주기로 KST 시각을 확인해 지정 시(`retention_run_hour`)에 하루 1회 `run_once()`를 실행한다."""
        self.heartbeat.beat("starting", force=True)
        while not self._stop.wait(60.0):
            try:
                now = now_kst()
                today = now.strftime("%Y-%m-%d")
                if now.hour == self.settings.retention_run_hour and self._last_run_date != today:
                    self._last_run_date = today
                    if not self.db.try_named_lock(LOCK_NAME, 0):
                        continue  # 다른 프로세스(Spring 등)가 오늘 몫을 실행 중
                    try:
                        res = self.run_once()
                    finally:
                        self.db.release_named_lock(LOCK_NAME)
                    self.heartbeat.beat("ok", {"lastRun": today, "deleted": res.get("deleted", 0)}, force=True)
                else:
                    self.heartbeat.beat("idle", {"lastRun": self._last_run_date})
            except Exception as exc:
                logger.warning("RetentionWorker error: %s", exc)
