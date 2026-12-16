"""sensor-compute-ai 최상위 애플리케이션 패키지.

역할 및 책임:
- 진동(ADXL MEMS 3축·PIEZO 압전) 및 초음파(ULTRASONIC) 센서 패킷의 디코딩과 신호처리(필터·FFT·Welch PSD·SRSS·dB SPL).
- 초음파 이상 진단용 1D CNN ProtoNet AI 모델의 비동기 학습·수동/자동 추론 및 모델 파일 저장소 관리.
- 매시간 통계 집계(StatsWorker), 자동 추론(AutoInferWorker), 현장 센서 상태 감시(SiteWatchWorker),
  일일 패킷 보관 삭제(RetentionWorker) 백그라운드 워커 운영.

주요 연동 대상:
- Spring 백엔드(내부 HTTP API `X-Internal-Token` 인증 연동), MariaDB 11(PyMySQL),
  로컬/PVC 모델 파일 스토리지(`/data/models`), MQTT Ingestor 헬스 엔드포인트, PyTorch/NumPy/SciPy.
"""
