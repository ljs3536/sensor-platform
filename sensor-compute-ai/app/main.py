"""`sensor-compute-ai` 내부 HTTP API 서버 및 백그라운드 워커 생명주기 진입점 (FastAPI, 포트 8000).

역할 및 책임:
- `create_app()` 팩토리로 FastAPI 앱을 구성하고 `COMPUTE_ROLE(all|api|worker)`에 따라
  백그라운드 워커 4종(자동추론·통계·현장감시·보관삭제)과 AI 추론/학습 서브프로세스 풀의 시작·종료를 관리한다.
- K8s 헬스 프로브(`/health/live`, `/health/ready`) 및 Spring 백엔드 전용 내부 엔드포인트
  (`/internal/compute/*`, `/internal/ai/*`, `/internal/stats/*`)를 `X-Internal-Token` 상수시간 검증으로 보호한다.

주요 연동 대상:
- Spring 백엔드(내부 REST 호출), MariaDB 11(`app.db`), 모델 스토리지(`app.storage`),
  신호처리 서비스(`app.vibration_service`, `app.settings_schema`), AI 서비스(`app.ai.ai_service`),
  백그라운드 워커(`app.workers.*`), FastAPI/Uvicorn.
"""

from __future__ import annotations

import hmac
import logging
from contextlib import asynccontextmanager
from typing import Any

from fastapi import Depends, FastAPI, Header, HTTPException
from fastapi.responses import JSONResponse

from app import settings_schema, ultrasonic_db
from app.ai.ai_service import AiService
from app.config import Settings
from app.db import Database
from app.storage import LocalModelStorage, ModelStorage
from app.vibration_service import (
    compute_analysis_export,
    compute_ultrasonic_packets,
    compute_velocity_history,
    compute_vibration_from_frames,
    compute_vibration_packets,
)
from app.workers.auto_infer_worker import AutoInferWorker
from app.workers.retention_worker import RetentionWorker
from app.workers.site_watch_worker import SiteWatchWorker
from app.workers.stats_worker import StatsWorker

logging.basicConfig(
    level=logging.INFO,
    format="%(asctime)s %(levelname)s [%(name)s] %(message)s",
)
logger = logging.getLogger("sensor_compute_ai.main")


def create_app(
    settings: Settings | None = None,
    *,
    db: Database | None = None,
    storage: ModelStorage | None = None,
) -> FastAPI:
    """FastAPI 애플리케이션 인스턴스를 생성하고 의존성·생명주기·내부 API 라우트를 등록한다.

    Args:
        settings: 런타임 설정(`None`이면 환경 변수에서 로드).
        db: 주입할 `Database` 인스턴스(테스트용 Mock 주입 지원).
        storage: 주입할 `ModelStorage` 인스턴스(테스트용 임시 저장소 주입 지원).

    Returns:
        설정이 완료된 `FastAPI` 앱 객체.
    """
    cfg = settings or Settings.from_env()
    database = db or Database(cfg)
    model_storage = storage or LocalModelStorage(cfg.model_dir, seed_dir=cfg.default_model_seed_dir)
    ai_service = AiService(cfg, database, model_storage)
    stats_worker = StatsWorker(cfg, database)
    # worker 또는 all 역할일 때만 백그라운드 폴링 워커를 인스턴스화한다(api 전용 Pod 중복 실행 차단).
    auto_infer_worker = AutoInferWorker(cfg, database, ai_service) if cfg.run_worker else None
    # Phase B: 현장 감시·보관 삭제는 Spring이 기본 담당. compute 쪽은 되돌림(rollback)용으로 플래그를 켤 때만 돈다.
    site_watch_worker = SiteWatchWorker(cfg, database) if cfg.run_worker and cfg.site_watch_enabled else None
    retention_worker = RetentionWorker(cfg, database) if cfg.run_worker and cfg.retention_enabled else None

    @asynccontextmanager
    async def lifespan(_app: FastAPI):
        """FastAPI 기동·종료 시 모델 시드 복사, 고아 정리, 워커 4종 및 AI 서브프로세스 풀을 순차 제어한다."""
        logger.info(
            "Starting sensor-compute-ai (COMPUTE_ROLE=%s, site_watch=%s, retention=%s)",
            cfg.compute_role,
            "on" if site_watch_worker is not None else "off(spring)",
            "on" if retention_worker is not None else "off(spring)",
        )
        # 고아 training 행·모델 파일 정리는 학습을 실제로 돌리는 역할(api/all)만 한다.
        # 웹/작업 분리 시 worker가 정리하면 api에서 진행 중인 학습을 failed로 바꾸고 파일을 지우는 경합이 생긴다.
        if cfg.run_api:
            ai_service.startup_cleanup()
        else:
            model_storage.seed_default_model()
        if cfg.run_worker:
            if auto_infer_worker is not None:
                auto_infer_worker.start()
            stats_worker.start()
            if site_watch_worker is not None:
                site_watch_worker.start()
            if retention_worker is not None:
                retention_worker.start()

        try:
            yield
        finally:
            # 종료 시 워커 스레드를 역순으로 정지한 뒤 마지막에 AI 서브프로세스 풀을 정리한다.
            logger.info("Shutting down sensor-compute-ai (COMPUTE_ROLE=%s)", cfg.compute_role)
            if retention_worker is not None:
                retention_worker.stop()
            if site_watch_worker is not None:
                site_watch_worker.stop()
            stats_worker.stop()
            if auto_infer_worker is not None:
                auto_infer_worker.stop()
            ai_service.shutdown()

    app = FastAPI(title="sensor-compute-ai", version="1.0.0", lifespan=lifespan)
    app.state.settings = cfg
    app.state.db = database
    app.state.storage = model_storage
    app.state.ai_service = ai_service
    app.state.stats_worker = stats_worker
    app.state.auto_infer_worker = auto_infer_worker
    app.state.site_watch_worker = site_watch_worker
    app.state.retention_worker = retention_worker

    def verify_internal_token(x_internal_token: str | None = Header(default=None, alias="X-Internal-Token")) -> None:
        """Spring 백엔드와의 내부 통신용 `X-Internal-Token` 헤더를 상수시간 비교로 검증한다."""
        if not cfg.internal_token:
            return
        if not x_internal_token or not hmac.compare_digest(x_internal_token, cfg.internal_token):
            raise HTTPException(status_code=401, detail="유효하지 않은 X-Internal-Token 입니다.")

    # ---------------- 헬스 프로브 (K8s livenessProbe / readinessProbe) ----------------
    @app.get("/health/live")
    def health_live() -> dict[str, bool]:
        """프로세스 생존 여부를 확인하는 경량 Liveness 프로브(`GET /health/live`)."""
        return {"ok": True}

    @app.get("/health/ready")
    def health_ready():
        """MariaDB 연결과 AI 추론/학습 워커 풀 생존 여부를 점검하는 Readiness 프로브(`GET /health/ready`).

        하나라도 비정상이면 HTTP 503을 반환한다.
        """
        db_ok = database.ping()
        wh = ai_service.worker_health()
        infer_ok = wh["infer_workers"]["alive"] > 0
        train_ok = (wh["train_workers"]["alive"] > 0) if cfg.run_api else True
        ok = bool(db_ok and infer_ok and train_ok)
        body = {
            "ok": ok,
            "role": cfg.compute_role,
            "db_ok": db_ok,
            "infer_workers": wh["infer_workers"],
            "train_workers": wh["train_workers"],
            "active_train": ai_service.active_train_info(),
        }
        return JSONResponse(status_code=200 if ok else 503, content=body)

    # ---------------- 신호처리 API ----------------
    def _groups(body: dict[str, Any]) -> list[list[int]]:
        """요청 본문의 `groups`(2차원 packetId 정수 목록)를 검증·정규화한다."""
        raw = body.get("groups") or []
        if not isinstance(raw, list):
            raise HTTPException(status_code=400, detail="groups는 packetId 목록의 목록이어야 합니다.")
        return [[int(x) for x in g] for g in raw if isinstance(g, list) and g]

    def _run(label: str, fn):
        """신호처리 핸들러 공통 예외 변환기(`ValueError` -> 400, 기타 예외 -> 로깅 후 500)."""
        try:
            return fn()
        except HTTPException:
            raise
        except ValueError as exc:
            raise HTTPException(status_code=400, detail=str(exc)) from exc
        except Exception as exc:
            logger.exception("%s failed", label)
            raise HTTPException(status_code=500, detail=str(exc)) from exc

    @app.post("/internal/compute/vibration", dependencies=[Depends(verify_internal_token)])
    def internal_compute_vibration(body: dict[str, Any]) -> dict[str, Any]:
        """진동 분석 화면 곡선·IFFT 검증 API(`POST /internal/compute/vibration`).

        `packetIds`(현재 세트) 또는 `groups`(화면 목록 순서의 세트 묶음)+`index`(현재 묶음)를 받아
        RAW/FFT/FFT Linear Averaging/다중 패킷 Welch PSD/SRSS/gN/한계선 또는 IFFT 검증 결과를 반환한다.
        """
        packet_ids = [int(x) for x in (body.get("packetIds") or [])]
        groups = _groups(body)
        if not packet_ids and not groups:
            raise HTTPException(status_code=400, detail="packetIds 또는 groups가 필요합니다.")
        return _run("compute vibration", lambda: compute_vibration_packets(
            database,
            packet_ids,
            body.get("options"),
            mode=str(body.get("mode") or "curves"),
            groups=groups,
            index=int(body.get("index") or 0),
        ))

    @app.post("/internal/compute/vibration-history", dependencies=[Depends(verify_internal_token)])
    def internal_compute_vibration_history(body: dict[str, Any]) -> dict[str, Any]:
        """세트(MEMS)/패킷(PIEZO)별 독립 Welch PSD 속도 RMS(mm/s) 시간 이력 API(`POST /internal/compute/vibration-history`)."""
        groups = _groups(body)
        if not groups:
            raise HTTPException(status_code=400, detail="groups가 필요합니다.")
        return _run("compute vibration history", lambda: compute_velocity_history(database, groups, body.get("options")))

    @app.post("/internal/compute/vibration-export", dependencies=[Depends(verify_internal_token)])
    def internal_compute_vibration_export(body: dict[str, Any]) -> dict[str, Any]:
        """분석 데이터 ZIP(CSV 4종 + 설정 JSON) 생성 API(`POST /internal/compute/vibration-export`).

        ZIP 바이트는 Base64 문자열(`contentBase64`)과 파일명·요약 메타와 함께 반환한다.
        """
        groups = _groups(body)
        if not groups:
            raise HTTPException(status_code=400, detail="groups가 필요합니다.")
        return _run("compute vibration export", lambda: compute_analysis_export(database, groups, body.get("options")))

    @app.post("/internal/compute/vibration-frame", dependencies=[Depends(verify_internal_token)])
    def internal_compute_vibration_frame(body: dict[str, Any]) -> dict[str, Any]:
        """실시간 수신 모니터·`fft-check` 전용 프레임 직접 계산 API(`POST /internal/compute/vibration-frame`).

        DB에 저장된 MEMS 보정·장치별 SRSS 한계를 참조하되, DB 순단 시에도 공장 기본값으로 계속 계산한다.
        """
        frames = body.get("frames") or []
        if not frames:
            raise HTTPException(status_code=400, detail="frames가 필요합니다.")
        return _run("compute vibration-frame", lambda: compute_vibration_from_frames(
            str(body.get("sensorType") or "ADXL"),
            frames,
            body.get("options"),
            mode=str(body.get("mode") or "curves"),
            device=str(body.get("device") or ""),
            db=database,
        ))

    @app.post("/internal/compute/ultrasonic", dependencies=[Depends(verify_internal_token)])
    def internal_compute_ultrasonic(body: dict[str, Any]) -> dict[str, Any]:
        """초음파 패킷 스펙트럼 크기(M) 및 추정 dB SPL 변환 API(`POST /internal/compute/ultrasonic`)."""
        packet_ids = body.get("packetIds") or []
        if not packet_ids:
            raise HTTPException(status_code=400, detail="packetIds가 필요합니다.")
        try:
            return compute_ultrasonic_packets(database, [int(x) for x in packet_ids])
        except ValueError as exc:
            raise HTTPException(status_code=400, detail=str(exc)) from exc
        except Exception as exc:
            logger.exception("compute ultrasonic failed")
            raise HTTPException(status_code=500, detail=str(exc)) from exc

    # ---------------- 계산 설정 기본값 · 검증 (Spring 설정 저장 전 단일 출처) ----------------
    @app.get("/internal/compute/defaults", dependencies=[Depends(verify_internal_token)])
    def internal_compute_defaults() -> dict[str, Any]:
        """분석·보정·통계 설정의 현재 DB 저장값 및 공장 기본값·선택 옵션 목록을 반환한다(`GET /internal/compute/defaults`)."""
        return settings_schema.defaults(database)

    @app.post("/internal/compute/validate", dependencies=[Depends(verify_internal_token)])
    def internal_compute_validate(body: dict[str, Any]) -> dict[str, Any]:
        """Spring 설정 저장 전 계산 설정(`mems_correction`/`mems_lsb_scale`/`ultrasonic_db`/`stat_profile`)을 검증·정규화한다."""
        kind = str((body or {}).get("kind") or "").strip()
        try:
            value = settings_schema.validate(kind, (body or {}).get("value"), database)
        except ValueError as exc:
            raise HTTPException(status_code=400, detail=str(exc)) from exc
        out: dict[str, Any] = {"ok": True, "kind": kind, "value": value}
        if kind == "stat_profile":
            out["summary"] = settings_schema.stat_profile_summary(value)
        elif kind == "ultrasonic_db":
            out["formula"] = ultrasonic_db.describe(value)
        return out

    # ---------------- AI 추론 · 비동기 학습 · 모델 파일 관리 ----------------
    @app.post("/internal/ai/infer", dependencies=[Depends(verify_internal_token)])
    def internal_ai_infer(body: dict[str, Any]) -> dict[str, Any]:
        """초음파 패킷 1건에 대해 지정 AI 모델로 수동 추론을 실행하고 `ai_infer`에 기록한다(`POST /internal/ai/infer`)."""
        if body.get("modelId") is None or body.get("packetId") is None:
            raise HTTPException(status_code=400, detail="modelId와 packetId가 필요합니다.")
        try:
            created_by = None if body.get("createdBy") in (None, "") else int(body["createdBy"])
            return ai_service.infer_manual(int(body["modelId"]), int(body["packetId"]), created_by=created_by)
        except LookupError as exc:
            raise HTTPException(status_code=404, detail=str(exc)) from exc
        except ValueError as exc:
            raise HTTPException(status_code=400, detail=str(exc)) from exc
        except Exception as exc:
            logger.exception("ai manual infer failed")
            raise HTTPException(status_code=500, detail=str(exc)) from exc

    @app.post("/internal/ai/train", dependencies=[Depends(verify_internal_token)])
    def internal_ai_train(body: dict[str, Any]):
        """초음파 One-class ProtoNet 비동기 모델 학습을 접수한다(`POST /internal/ai/train`, 202 Accepted).

        이미 다른 학습이 실행 중이면 HTTP 409(Conflict)를 반환한다.
        """
        if body.get("modelId") is None:
            raise HTTPException(status_code=400, detail="modelId가 필요합니다.")
        try:
            res = ai_service.start_train_async(
                int(body["modelId"]),
                [int(x) for x in (body.get("packetIds") or [])],
                body.get("params"),
            )
            return JSONResponse(status_code=202, content=res)
        except OverflowError as exc:
            raise HTTPException(status_code=409, detail=str(exc)) from exc
        except LookupError as exc:
            raise HTTPException(status_code=404, detail=str(exc)) from exc
        except ValueError as exc:
            raise HTTPException(status_code=400, detail=str(exc)) from exc
        except Exception as exc:
            logger.exception("ai train enqueue failed")
            raise HTTPException(status_code=500, detail=str(exc)) from exc

    @app.post("/internal/ai/train/{model_id}/cancel", dependencies=[Depends(verify_internal_token)])
    def internal_ai_train_cancel(model_id: int) -> dict[str, Any]:
        """진행 중인 AI 모델 학습을 즉시 중단하고 임시 파일 정리 후 `canceled`로 전환한다."""
        try:
            return ai_service.cancel_train(model_id)
        except Exception as exc:
            logger.exception("ai train cancel failed")
            raise HTTPException(status_code=500, detail=str(exc)) from exc

    @app.get("/internal/ai/train/status", dependencies=[Depends(verify_internal_token)])
    def internal_ai_train_status() -> dict[str, Any]:
        """현재 실행 중인 학습 작업 정보와 추론/학습 워커 풀 상태를 반환한다(`GET /internal/ai/train/status`)."""
        return {
            "ok": True,
            "active": ai_service.active_train_info(),
            "workers": ai_service.worker_health(),
        }

    @app.delete("/internal/ai/models/{file_key}", dependencies=[Depends(verify_internal_token)])
    def internal_ai_delete_model(file_key: str) -> dict[str, Any]:
        """지정 `file_key`의 모델 파일(`.ckpt`, `_prototype.npy`)을 스토리지에서 삭제한다(`default` 금지)."""
        try:
            return ai_service.delete_model_files(file_key)
        except ValueError as exc:
            raise HTTPException(status_code=400, detail=str(exc)) from exc
        except Exception as exc:
            logger.warning("model file delete warning (%s): %s", file_key, exc)
            return {"ok": False, "fileKey": file_key, "error": str(exc)}

    # ---------------- 통계 재집계 ----------------
    @app.post("/internal/stats/rebuild", dependencies=[Depends(verify_internal_token)])
    def internal_stats_rebuild(body: dict[str, Any]):
        """진동/초음파 매시간 통계 전체 재집계를 비동기로 트리거한다(`POST /internal/stats/rebuild`, 202 Accepted)."""
        target = str((body or {}).get("target") or "all").strip().lower()
        try:
            started = stats_worker.trigger_rebuild_async(target)
        except ValueError as exc:
            raise HTTPException(status_code=400, detail=str(exc)) from exc
        if not started:
            raise HTTPException(status_code=409, detail="통계 재집계가 이미 진행 중입니다.")
        return JSONResponse(status_code=202, content={"ok": True, "accepted": True, "target": target})

    @app.get("/internal/stats/status", dependencies=[Depends(verify_internal_token)])
    def internal_stats_status() -> dict[str, Any]:
        """통계 재집계 진행 상태와 진동·초음파 최근 집계 시각을 반환한다(`GET /internal/stats/status`)."""
        return stats_worker.status()

    return app


if __name__ == "__main__":
    import uvicorn

    uvicorn.run("app.main:create_app", factory=True, host="0.0.0.0", port=8000, workers=1)
