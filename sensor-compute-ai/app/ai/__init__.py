"""초음파 이상 진단 AI 서브패키지 (1D CNN One-Class ProtoNet 학습·추론 워커 풀).

역할 및 책임:
- 초음파 320빈 스펙트럼 기반 1D CNN 특징 추출기(`model_ultrasonic_cnn`),
  시계열 가상 이상 증강(`taug`), One-Class ProtoNet 데이터셋·배치 샘플러(`dataset`)·유클리드 거리(`loss`),
  원자적 모델 파일 입출력(`model_io`), 격리된 추론/학습 서브프로세스 워커(`worker_infer`, `worker_train`),
  워커 풀 관리자(`worker_pool`) 및 서비스 오케스트레이터(`ai_service`)를 제공한다.

주요 연동 대상:
- PyTorch / PyTorch Lightning, SciPy(`CubicSpline`), NumPy, MariaDB(`ai_model`, `ai_infer`, `device`),
  로컬/PVC 모델 저장소(`/data/models`).
"""
