"""커서(`worker_cursor`) + `inserted_at` 안정구간 기반 속도 제한 순차 초음파 자동 추론 워커.

역할 및 책임:
- `id > cursor AND inserted_at < NOW(3) - stable_window_s` 조건으로 패킷을 조회해
  동시 트랜잭션 커밋 순서 역전으로 인한 패킷 누락을 차단한다.
- AI 재시작·다운타임 중 적체된 패킷도 건너뛰지 않고 순차 처리하되,
  `AUTO_INFER_MAX_PER_SEC` 속도 제한을 걸어 실시간 수동 API 요청 지연을 방지한다.
- 영구 디코드 불가 패킷(`ValueError`)은 경고 후 커서를 진행하고, AI/DB 일시 장애 시에는
  커서를 멈추어 다음 주기에 재시도함으로써 이상 판정 누락을 방지한다.

주요 연동 대상:
- `app.db.Database`(`worker_cursor`, `packet`, `app_setting`), `app.ai.ai_service.AiService`, `app.main`.
"""

from __future__ import annotations

import logging
import threading
import time
from typing import Any

from app.ai.ai_service import AiService
from app.config import Settings
from app.db import Database
from app.workers.heartbeat import Heartbeat

logger = logging.getLogger("sensor_compute_ai.auto_infer_worker")

CURSOR_KEY = "auto_infer"


class AutoInferWorker:
    """초음파 패킷을 커서 기반으로 순차 자동 추론하는 데몬 워커."""

    def __init__(self, settings: Settings, db: Database, ai_service: AiService) -> None:
        """폴링·안정구간·속도제한 설정, DB, AI 서비스와 누적 카운터를 초기화한다."""
        self.settings = settings
        self.db = db
        self.ai = ai_service
        self._stop = threading.Event()
        self._thread: threading.Thread | None = None
        self._last_infer_ts = 0.0
        self.total_inferred = 0
        self.total_skipped = 0
        self.heartbeat = Heartbeat(db, "auto_infer", max(5.0, settings.auto_infer_poll_s), settings.compute_role, min_gap_s=15.0)

    def start(self) -> None:
        """자동 추론 데몬 스레드(`worker-auto-infer`)를 시작한다(이미 실행 중이면 무시)."""
        if self._thread is not None and self._thread.is_alive():
            return
        self._stop.clear()
        self._thread = threading.Thread(target=self._loop, name="worker-auto-infer", daemon=True)
        self._thread.start()
        logger.info(
            "AutoInferWorker started (poll=%.1fs, stable=%ds, rate_limit=%.1f/s)",
            self.settings.auto_infer_poll_s,
            self.settings.stable_window_s,
            self.settings.auto_infer_rate_limit_hz,
        )

    def stop(self, timeout: float = 5.0) -> None:
        """중지 이벤트를 설정하고 데몬 스레드 종료를 최대 `timeout`초 대기한다."""
        self._stop.set()
        if self._thread is not None and self._thread.is_alive():
            self._thread.join(timeout=timeout)
        self._thread = None

    def _is_globally_enabled(self) -> bool:
        """`app_setting.auto_infer.enabled` 전역 자동 추론 스위치 값을 조회한다(미설정 시 True)."""
        setting = self.db.get_setting("auto_infer")
        if isinstance(setting, dict):
            return bool(setting.get("enabled", True))
        return True

    def _wait_rate_limit(self) -> None:
        """초당 최대 추론 횟수(`auto_infer_rate_limit_hz`)를 넘지 않도록 최소 간격만큼 대기한다."""
        min_gap = 1.0 / max(0.1, self.settings.auto_infer_rate_limit_hz)
        now = time.monotonic()
        wait = (self._last_infer_ts + min_gap) - now
        if wait > 0:
            self._stop.wait(wait)
        self._last_infer_ts = time.monotonic()

    def run_once(self) -> dict[str, Any]:
        """안정구간을 통과한 다음 배치(최대 `auto_infer_batch_size`건)를 순차 처리하고 커서를 전진시킨다."""
        cursor_id = self.db.get_cursor(CURSOR_KEY)
        rows = self.db.fetch_stable_packets_after(
            cursor_id=cursor_id,
            stable_window_s=self.settings.stable_window_s,
            limit=self.settings.auto_infer_batch_size,
        )
        if not rows:
            return {"fetched": 0, "inferred": 0, "skipped": 0, "cursor": cursor_id}

        enabled = self._is_globally_enabled()
        inferred = 0
        skipped = 0
        last_processed_id = cursor_id

        for row in rows:
            if self._stop.is_set():
                break
            pid = int(row["id"])
            # 전역 자동 추론 OFF이거나 초음파 이외 센서 패킷은 추론 없이 커서만 전진한다.
            if not enabled or str(row.get("sensor_type") or "").upper() != "ULTRASONIC":
                last_processed_id = pid
                skipped += 1
                continue

            self._wait_rate_limit()
            if self._stop.is_set():
                break
            try:
                res = self.ai.infer_auto_packet(row)
                if res is not None:
                    inferred += 1
                else:
                    skipped += 1
                last_processed_id = pid
            except ValueError as exc:
                # 손상된 HEX 등 영구 디코드 불가 패킷은 경고만 남기고 커서를 진행해 영구 정체를 막는다
                logger.warning("Skipping undecodable ultrasonic packet id=%s: %s", pid, exc)
                skipped += 1
                last_processed_id = pid
            except Exception as exc:
                # AI 워커/DB 일시 장애: 커서를 더 이상 넘기지 않고 다음 주기에 재시도 (이상 누락 방지)
                logger.error("Auto-infer transient failure at packet id=%s (will retry): %s", pid, exc)
                break

        if last_processed_id > cursor_id:
            self.db.set_cursor(CURSOR_KEY, last_processed_id)
        self.total_inferred += inferred
        self.total_skipped += skipped
        return {"fetched": len(rows), "inferred": inferred, "skipped": skipped, "cursor": last_processed_id}

    def _loop(self) -> None:
        """중지 신호 전까지 배치를 반복 처리한다(밀린 배치가 가득 차면 대기 없이 즉시 이어서 처리)."""
        self.heartbeat.beat("starting", force=True)
        while not self._stop.is_set():
            try:
                res = self.run_once()
                self.heartbeat.beat("ok", {"inferred": self.total_inferred, "skipped": self.total_skipped})
                # 밀린 배치가 가득 찼으면 대기 없이 다음 배치로 계속 따라잡기(속도 제한은 내부 적용)
                if res["fetched"] >= self.settings.auto_infer_batch_size and res["cursor"] > 0:
                    continue
            except Exception as exc:
                logger.warning("AutoInferWorker cycle error: %s", exc)
                self.heartbeat.beat("error", {"error": str(exc)[:200]})
            self._stop.wait(self.settings.auto_infer_poll_s)
