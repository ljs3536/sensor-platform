# `sensor-ingestor` 세부 가이드

> **범위**: `sensor-ingestor/` 폴더의 파일별 역할과 주요 클래스·함수·컴포넌트 (MQTT 실시간 수신 · DB/CSV/스풀 적재 · 실시간 푸시, 현재 코드 기준)  
> **다른 서비스**: [backend-spring-세부-가이드.md](./backend-spring-세부-가이드.md) · [frontend-react-세부-가이드.md](./frontend-react-세부-가이드.md) · [sensor-ai-세부-가이드.md](./sensor-ai-세부-가이드.md)  
> **관련 문서**: 전체 구성은 [README.md](../README.md), 구현 방식은 [개발자-구현-가이드.md](./개발자-구현-가이드.md), 배포 파일(`deploy/`)은 [운영-배포-가이드.md](./운영-배포-가이드.md) 1장

| 항목 | 내용 |
| :--- | :--- |
| 역할 | MQTT 영구 세션 실시간 수신·분류·디코딩·중복 제거·3축 그루핑·단일 큐 MariaDB 적재·스풀/격리·CSV 백업/가져오기·명령 발행·실시간 이벤트 푸시 |
| 기술 스택 | Python 3.11, FastAPI, paho-mqtt, NumPy, PyMySQL |
| 핵심 소스 수 | `.py` 13 (테스트 4) |
| 포트 | `8100` (내부 전용, `X-Internal-Token`) |

---

## 1. 애플리케이션 모듈 (`app/`, 13개)

| 파일 경로 (`sensor-ingestor/app/`) | 역할 요약 |
| :--- | :--- |
| `__init__.py` · `config.py` | 패키지 초기화, 불변 `Settings`(DB·MQTT 영구 세션·스풀·`SPRING_INTERNAL_URL` 등) 및 KST 시각 정규화 |
| `main.py` | FastAPI 내부 HTTP 서버(포트 8100, `X-Internal-Token` 인증), `/health/live`, `/health/ready`(`live_push` 지표 포함), `/internal/ingestor/*` |
| `ingestor_service.py` | MQTT 영구 세션(`V/#`, `D/#`, `S/#`), 수신 패킷 분류·디코드, `CsvWriter`·`DbWriter`·`LivePusher` 분배, 초음파 `MODE 1` 2패킷 후 retain 자동 삭제, 다중 MAC 명령·STOP 3단계 전환 |
| `commands.py` | 진동·초음파 명령 256B 검증, JSON 생성, 최대 100대 병렬 PUBACK 발행 |
| `decode.py` | 진동/초음파 분류, 신규 `acqStatus` 프로토콜 점검, 언이스케이프, HEX → NumPy 디코드, MAC·샘플레이트 정규화 |
| `dedup.py` · `grouping.py` | 실시간·스풀·CSV 공통 결정론적 `dedup_key` 생성, ADXL `seq` 하위 4비트 기반 X→Y→Z 3축 `set_key` 할당 |
| `db_writer.py` · `spool.py` | 단일 쓰기 스레드 큐, MariaDB 장애 시 `fsync` JSONL 스풀 적재, 복구 시 시간순 재적재, 포이즌 레코드 `SAVEPOINT` 격리(`quarantine/`)와 격리 현황 요약(`quarantine_summary`)·보관 일수 지난 격리 파일 자동 삭제(`prune_quarantine`), 읽기 전용 TTL 캐시 |
| `csv_writer.py` · `csv_importer.py` | 세션별 HEX/디코딩 CSV 비동기 백업 및 `heapq.merge` 외부 병합 정렬 대용량 CSV DB 가져오기 |
| `live_push.py` | 실시간 모니터 이벤트(패킷·설정·로그)를 `backend-spring` `/internal/live/events`로 비차단 배치 푸시(Spring 장애 시 백오프·버림으로 수집 격리) |

## 2. 설정 · 테스트 · 도구
- `Dockerfile`, `requirements.txt`, `.dockerignore`, `tests/test_phase1_unit.py`, `tests/test_phase1_resilience.py`, `tests/test_phase1_service.py`, `tests/test_phase_c_live_push.py`, `tools/observe_tick_seq.py`.
