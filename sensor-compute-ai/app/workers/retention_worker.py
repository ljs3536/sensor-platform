"""일일 packet 보관 삭제 배치 워커 (DDL 4장 · 보완사항 1.2 · 1.5).

- compute-worker(replicas: 1)가 매일 새벽 03:00(KST) 실행한다.
- app_setting.retention_days.days (초기값 180, 0이면 삭제 안 함)를 따른다.
- 단일 테이블 DELETE ... NOT EXISTS (ai_model_packet) ORDER BY id ASC LIMIT 1000 반복 실행으로
  학습 패킷을 보호하고 MariaDB 락 경합을 최소화한다.
"""

from __future__ import annotations

import logging
import threading
import time
from typing import Any

from app.config import Settings, now_kst
from app.db import Database

logger = logging.getLogger("sensor_compute_ai.retention_worker")


class RetentionWorker:
    def __init__(self, settings: Settings, db: Database) -> None:
        self.settings = settings
        self.db = db
        self._stop = threading.Event()
        self._thread: threading.Thread | None = None
        self._last_run_date = ""

    def start(self) -> None:
        if self._thread is not None and self._thread.is_alive():
            return
        self._stop.clear()
        self._thread = threading.Thread(target=self._loop, name="worker-retention", daemon=True)
        self._thread.start()
        logger.info("RetentionWorker started (daily at %02d:00 KST)", self.settings.retention_run_hour)

    def stop(self, timeout: float = 5.0) -> None:
        self._stop.set()
        if self._thread is not None and self._thread.is_alive():
            self._thread.join(timeout=timeout)
        self._thread = None

    def get_retention_days(self) -> int:
        val = self.db.get_setting("retention_days")
        if isinstance(val, dict) and "days" in val:
            try:
                return max(0, int(val["days"]))
            except (TypeError, ValueError):
                return 180
        return 180

    def run_once(self) -> dict[str, Any]:
        days = self.get_retention_days()
        if days <= 0:
            return {"days": days, "deleted": 0, "batches": 0, "skipped": True}
        limit = self.settings.retention_batch_size
        total_deleted = 0
        batches = 0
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
        while not self._stop.wait(60.0):
            try:
                now = now_kst()
                today = now.strftime("%Y-%m-%d")
                if now.hour == self.settings.retention_run_hour and self._last_run_date != today:
                    self._last_run_date = today
                    self.run_once()
            except Exception as exc:
                logger.warning("RetentionWorker error: %s", exc)
