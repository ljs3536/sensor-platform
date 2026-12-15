"""sensor-compute-ai 내부 HTTP API 서버 (FastAPI, 포트 8000, COMPUTE_ROLE=all|api|worker)."""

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
    compute_ultrasonic_packets,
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
    cfg = settings or Settings.from_env()
    database = db or Database(cfg)
    model_storage = storage or LocalModelStorage(cfg.model_dir, seed_dir=cfg.default_model_seed_dir)
    ai_service = AiService(cfg, database, model_storage)
    stats_worker = StatsWorker(cfg, database)
    auto_infer_worker = AutoInferWorker(cfg, database, ai_service) if cfg.run_worker else None
    site_watch_worker = SiteWatchWorker(cfg, database) if cfg.run_worker else None
    retention_worker = RetentionWorker(cfg, database) if cfg.run_worker else None

    @asynccontextmanager
    async def lifespan(_app: FastAPI):
        logger.info("Starting sensor-compute-ai (COMPUTE_ROLE=%s)", cfg.compute_role)
        # 기동 시 기본 모델 시드 복사 + (worker/all 역할 시) 고아 training/파일 정리
        if cfg.run_worker:
            ai_service.startup_cleanup()
            if auto_infer_worker is not None:
                auto_infer_worker.start()
            stats_worker.start()
            if site_watch_worker is not None:
                site_watch_worker.start()
            if retention_worker is not None:
                retention_worker.start()
        else:
            model_storage.seed_default_model()

        try:
            yield
        finally:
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
        if not cfg.internal_token:
            return
        if not x_internal_token or not hmac.compare_digest(x_internal_token, cfg.internal_token):
            raise HTTPException(status_code=401, detail="유효하지 않은 X-Internal-Token 입니다.")

    # ---------------- 헬스 프로브 (K8s livenessProbe / readinessProbe) ----------------
    @app.get("/health/live")
    def health_live() -> dict[str, bool]:
        return {"ok": True}

    @app.get("/health/ready")
    def health_ready():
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
    @app.post("/internal/compute/vibration", dependencies=[Depends(verify_internal_token)])
    def internal_compute_vibration(body: dict[str, Any]) -> dict[str, Any]:
        packet_ids = body.get("packetIds") or []
        if not packet_ids:
            raise HTTPException(status_code=400, detail="packetIds가 필요합니다.")
        try:
            return compute_vibration_packets(
                database,
                [int(x) for x in packet_ids],
                body.get("options"),
                mode=str(body.get("mode") or "curves"),
            )
        except ValueError as exc:
            raise HTTPException(status_code=400, detail=str(exc)) from exc
        except Exception as exc:
            logger.exception("compute vibration failed")
            raise HTTPException(status_code=500, detail=str(exc)) from exc

    @app.post("/internal/compute/vibration-frame", dependencies=[Depends(verify_internal_token)])
    def internal_compute_vibration_frame(body: dict[str, Any]) -> dict[str, Any]:
        """수신 모니터·fft-check 전용 (DB 순단 중에도 동작)."""
        frames = body.get("frames") or []
        if not frames:
            raise HTTPException(status_code=400, detail="frames가 필요합니다.")
        try:
            return compute_vibration_from_frames(
                str(body.get("sensorType") or "ADXL"),
                frames,
                body.get("options"),
                mode=str(body.get("mode") or "curves"),
                device=str(body.get("device") or ""),
                db=None,
            )
        except ValueError as exc:
            raise HTTPException(status_code=400, detail=str(exc)) from exc
        except Exception as exc:
            logger.exception("compute vibration-frame failed")
            raise HTTPException(status_code=500, detail=str(exc)) from exc

    @app.post("/internal/compute/ultrasonic", dependencies=[Depends(verify_internal_token)])
    def internal_compute_ultrasonic(body: dict[str, Any]) -> dict[str, Any]:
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
        return settings_schema.defaults(database)

    @app.post("/internal/compute/validate", dependencies=[Depends(verify_internal_token)])
    def internal_compute_validate(body: dict[str, Any]) -> dict[str, Any]:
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
        try:
            return ai_service.cancel_train(model_id)
        except Exception as exc:
            logger.exception("ai train cancel failed")
            raise HTTPException(status_code=500, detail=str(exc)) from exc

    @app.get("/internal/ai/train/status", dependencies=[Depends(verify_internal_token)])
    def internal_ai_train_status() -> dict[str, Any]:
        return {
            "ok": True,
            "active": ai_service.active_train_info(),
            "workers": ai_service.worker_health(),
        }

    @app.delete("/internal/ai/models/{file_key}", dependencies=[Depends(verify_internal_token)])
    def internal_ai_delete_model(file_key: str) -> dict[str, Any]:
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
        return stats_worker.status()

    return app


if __name__ == "__main__":
    import uvicorn

    uvicorn.run("app.main:create_app", factory=True, host="0.0.0.0", port=8000, workers=1)
