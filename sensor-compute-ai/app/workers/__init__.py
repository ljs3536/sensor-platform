"""백그라운드 워커 서브패키지 (`COMPUTE_ROLE=all` 또는 `worker` 단일 복제본에서 기동).

역할 및 책임:
- `AutoInferWorker`: 초음파 패킷 커서·3초 안정구간 기반 속도 제한 자동 AI 추론.
- `StatsWorker`: 영향 버킷 전체 재계산 방식 진동(`measurement`)·초음파(`ultra_stat`) 매시간 통계 집계 및 비동기 재집계.
- `SiteWatchWorker`: 현장 진동(8종)·초음파(6종) 센서 상태 평가, 이력 기록 및 알람(`alarm`/`lost`) 통지 훅 호출.
- `RetentionWorker`: 일일(기본 03:00 KST) 보관 기한 초과 `packet` 배치 삭제(AI 학습 패킷 보호).

주요 연동 대상:
- `app.main` (생명주기 관리), `app.db.Database`, `app.ai.ai_service.AiService`,
  `app.vibration_service`, `app.ultrasonic_db`, `app.limits`, MQTT Ingestor 헬스 API, Webhook.
"""
