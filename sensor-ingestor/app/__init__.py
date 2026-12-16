"""sensor-ingestor 애플리케이션 패키지 초기화 모듈.

역할 및 책임:
- 진동(PIEZO·ADXL) 및 초음파(ULTRASONIC) 센서의 MQTT 실시간 수집, 패킷 디코딩,
  단일 쓰기 큐 기반 MariaDB 저장, 장애 시 JSONL 스풀링/재적재, CSV 백업·가져오기,
  센서 제어 명령 발행 및 내부 FastAPI 상태/제어 API 모듈들을 묶는 최상위 패키지이다.

주요 연동 대상:
- MQTT 브로커(Mosquitto 등), MariaDB 11, 로컬 디스크(/data/csv, /data/spool), Spring 백엔드.
"""
