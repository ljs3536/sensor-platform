"""sensor-ai 최상위 애플리케이션 패키지(DB 미접근 순수 AI 추론·학습 엔진).

역할 및 책임:
- 초음파 이상 진단용 1D CNN ProtoNet AI 모델의 특징 배열 기반 추론·비동기 학습·취소 및 모델 파일 저장소 관리.
- PyTorch/Lightning 실행을 FastAPI 메인 프로세스와 격리된 서브프로세스 워커 풀(`worker_infer`, `worker_train`)로 운영.

주요 연동 대상:
- Spring 백엔드(내부 HTTP API `X-Internal-Token` 인증 연동), 로컬/PVC 모델 파일 스토리지(`/data/models`), PyTorch/NumPy.
"""
