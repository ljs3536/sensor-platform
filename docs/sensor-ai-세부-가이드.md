# `sensor-ai` 세부 가이드

> **범위**: `sensor-ai/` 폴더의 파일별 역할과 주요 클래스·함수·컴포넌트 (DB 미접근 순수 PyTorch AI 엔진, 현재 코드 기준)  
> **다른 서비스**: [backend-spring-세부-가이드.md](./backend-spring-세부-가이드.md) · [frontend-react-세부-가이드.md](./frontend-react-세부-가이드.md) · [sensor-ingestor-세부-가이드.md](./sensor-ingestor-세부-가이드.md)  
> **관련 문서**: 전체 구성은 [README.md](../README.md), 구현 방식은 [개발자-구현-가이드.md](./개발자-구현-가이드.md), 배포 파일(`deploy/`)은 [운영-배포-가이드.md](./운영-배포-가이드.md) 1장

| 항목 | 내용 |
| :--- | :--- |
| 역할 | **DB 미접근 순수 AI 엔진**: 초음파/진동 ProtoNet · HOKO 비동기 학습·추론·취소 및 모델 파일(`/data/models`) 단독 관리 |
| 기술 스택 | Python 3.11, FastAPI, PyTorch / Lightning, NumPy, SciPy |
| 핵심 소스 수 | `.py` 18 (테스트 3) |
| 포트 | `8000` (내부 전용, `X-Internal-Token`) |

---

## 1. 진입점 · 설정 · 스토리지 (`app/`, 4개)

| 파일 경로 (`sensor-ai/app/`) | 역할 요약 |
| :--- | :--- |
| `__init__.py` | `sensor-ai` 순수 AI 추론·학습 패키지 초기화 모듈 |
| `main.py` | FastAPI 내부 HTTP 서버(포트 8000, `X-Internal-Token` 인증). `/health/live`, `/health/ready`(지원 엔진 4종·워커 상태), `/internal/ai/infer`, `/internal/ai/train`, `/internal/ai/train/{id}`, `/cancel`, `/models/{file_key}`, `/models/cleanup` 제공 |
| `config.py` | DB 환경 변수 없는 순수 AI 런타임 설정(`INTERNAL_TOKEN`, `MODEL_DIR`, 추론/학습 워커 수·타임아웃, `USE_MOCK_AI`) |
| `storage.py` | `/data/models` 모델 저장소 추상화(`ModelStorage`) 및 로컬 구현(`LocalModelStorage`). `file_key` 경로 검증, `default` 모델 원자적 시드·삭제 보호, 고아/임시 파일 정리 |

## 2. AI 엔진 · 서브프로세스 풀 (`app/ai/`, 14개)

| 파일 경로 (`sensor-ai/app/ai/`) | 역할 요약 |
| :--- | :--- |
| `__init__.py` | 초음파·진동 AI 서브패키지 초기화 |
| `ai_service.py` | 추론/학습 서브프로세스 풀 오케스트레이션, 4종 엔진(`ultra_cnn_protonet`, `vib_protonet`, `ultra_hoko`, `vib_hoko`) 입력 검증, 단일 동시 학습 제어, 인메모리 결과 캐시(`_results`), 즉시 취소·고아 정리 |
| `worker_pool.py` | 장기 실행 서브프로세스(`worker_infer`, `worker_train`) JSONL 파이프 풀 관리, 타임아웃·크래시 재시작, `location` 단위 프로세스 `kill` 취소, 테스트용 `MockWorkerPool` |
| `worker_infer.py` | `--stdin` 추론 서브프로세스. 파일 `mtime_ns` 검증 LRU 캐시(32개)로 초음파 ProtoNet · 진동 ProtoNet · HOKO 모델 추론 및 채널별 `detail` 반환 |
| `worker_train.py` | `--stdin` 학습 서브프로세스(`nice +10`, `OMP_NUM_THREADS=2`). 고정 시드 분할, ProtoNet(초음파/진동) 및 HOKO 학습, `calc_threshold` 산출, 원자적 저장 |
| `model_ultrasonic_cnn.py` | 초음파 320빈용 5단 1D CNN 인코더(`Classifier`, `Downsample`, `AddCoords1D`, `init_weights`) |
| `model_vibe_cnn.py` | 진동 축별용 `SpatialAttention1D(k=7)` + 5단 1D CNN 인코더(`Classifier`) |
| `dataset.py` · `taug.py` · `loss.py` | ProtoNet 학습용 `LeakDataset`, `KAERIBatchSampler`, 7종 1D 시계열 가상 이상 `RandAugment`, 수치 안정 L2 거리 `euclidean_dist` |
| `hoko_field.py` | DV-HOKO 핵심 물리 신경망: `BalancedSubbandAttentionMixer`(Sinkhorn-Knopp 20회 32→4대역) 및 `DualViewKoopmanMoriField`(Koopman-Mori 3-View + Causal Transformer + 다중 구간 예측) |
| `model_hoko.py` | `HokoAnomaly`(VERSION 2): `prepare_signal`(512점 선형 보간), 32대역 해석적 포락선(`envelopes`), 고정 `scale`, 56차원 `state_base`, 정상 분포(`base_mean`/`base_std`) 기반 RMS z-거리 점수 |
| `engine_hoko.py` | 초음파(`ultra_hoko`)·진동(`vib_hoko`) 공용 HOKO 채널별 학습·번들 저장/로드·배율 추론 엔진 |
| `model_io.py` | `.ckpt`·`_prototype.npy` 쌍의 `.tmp → fsync → os.replace` 원자적 저장 및 재시도 안전 로드 |

## 3. 기본 모델 · 설정 · 테스트
- `Dockerfile`, `requirements.txt` (`pymysql` 제거됨), `.dockerignore`, `default_model/default.ckpt` · `default_prototype.npy`, `tests/test_phase2.py`(DB 미접근 순수 AI API 테스트), `tests/test_vib_protonet.py`, `tests/test_hoko.py`.
