"""DB 미접근 순수 AI 내부 HTTP API 서버 (FastAPI, 포트 8000, Phase D4).

역할 및 책임:
- DSP 계산, 통계 집계, 현장 감시, 보관 삭제, 자동 추론 스케줄링은 모두 `backend-spring`(Java)으로 이전되었으며,
  본 서버는 오직 특징 배열 기반 AI 추론·비동기 학습·취소·모델 파일 관리만 수행한다.
- MariaDB에 전혀 연결하지 않으며 `X-Internal-Token` 상수시간 검증으로 Spring 내부 호출만 허용한다.
"""

from __future__ import annotations

import hmac
import logging
from contextlib import asynccontextmanager
from typing import Any

from fastapi import Depends, FastAPI, Header, HTTPException
from fastapi.responses import JSONResponse

from app.ai.ai_service import ENGINES, AiService
from app.config import Settings
from app.storage import LocalModelStorage, ModelStorage

logging.basicConfig(
    level=logging.INFO,
    format="%(asctime)s %(levelname)s [%(name)s] %(message)s",
)
logger = logging.getLogger("sensor_ai.main")


def create_app(
    settings: Settings | None = None,
    *,
    storage: ModelStorage | None = None,
) -> FastAPI:
    """순수 AI FastAPI 애플리케이션 인스턴스를 생성한다."""
    cfg = settings or Settings.from_env()
    model_storage = storage or LocalModelStorage(cfg.model_dir, seed_dir=cfg.default_model_seed_dir)
    ai_service = AiService(cfg, model_storage)

    @asynccontextmanager
    async def lifespan(_app: FastAPI):
        logger.info("Starting sensor-ai (pure ML/DL engine, no DB)")
        ai_service.startup_cleanup()
        try:
            yield
        finally:
            logger.info("Shutting down sensor-ai")
            ai_service.shutdown()

    app = FastAPI(title="sensor-ai", version="2.0.0", lifespan=lifespan)
    app.state.settings = cfg
    app.state.storage = model_storage
    app.state.ai_service = ai_service

    def verify_internal_token(x_internal_token: str | None = Header(default=None, alias="X-Internal-Token")) -> None:
        if not cfg.internal_token:
            return
        if not x_internal_token or not hmac.compare_digest(x_internal_token, cfg.internal_token):
            raise HTTPException(status_code=401, detail="유효하지 않은 X-Internal-Token 입니다.")

    # ---------------- 헬스 프로브 ----------------
    @app.get("/health/live")
    def health_live() -> dict[str, Any]:
        return {"ok": True}

    @app.get("/health/ready")
    def health_ready():
        workers = ai_service.worker_health()
        infer_alive = workers["infer_workers"]["alive"] > 0
        body = {
            "ok": infer_alive,
            "role": "ai",
            "engines": list(ENGINES),
            "infer_workers": workers["infer_workers"],
            "train_workers": workers["train_workers"],
            "active_train": ai_service.active_train_info(),
        }
        return JSONResponse(status_code=200 if infer_alive else 503, content=body)

    # ---------------- AI 추론 · 학습 · 모델 파일 ----------------
    @app.post("/internal/ai/infer", dependencies=[Depends(verify_internal_token)])
    def internal_ai_infer(body: dict[str, Any]) -> dict[str, Any]:
        """특징 배열(단건 `features` 또는 배치 `items`)을 지정 `fileKey` 모델로 추론한다."""
        file_key = str((body or {}).get("fileKey") or "").strip()
        if not file_key:
            raise HTTPException(status_code=400, detail="fileKey가 필요합니다")
        try:
            return ai_service.infer_features(
                file_key,
                features=(body or {}).get("features"),
                items=(body or {}).get("items"),
            )
        except FileNotFoundError as exc:
            raise HTTPException(status_code=404, detail=str(exc)) from exc
        except ValueError as exc:
            raise HTTPException(status_code=400, detail=str(exc)) from exc
        except Exception as exc:
            logger.exception("ai infer failed")
            raise HTTPException(status_code=500, detail=str(exc)) from exc

    @app.post("/internal/ai/train", dependencies=[Depends(verify_internal_token)])
    def internal_ai_train(body: dict[str, Any]):
        """특징 배열 목록(`features`)으로 비동기 모델 학습을 접수한다(202 Accepted)."""
        model_id = (body or {}).get("modelId")
        file_key = str((body or {}).get("fileKey") or "").strip()
        features = (body or {}).get("features")
        if model_id is None or not file_key:
            raise HTTPException(status_code=400, detail="modelId와 fileKey가 필요합니다")
        try:
            res = ai_service.start_train_features(
                int(model_id),
                file_key,
                features if isinstance(features, list) else [],
                (body or {}).get("params"),
                arch=(body or {}).get("arch"),
                channels=(body or {}).get("channels"),
            )
            return JSONResponse(status_code=202, content=res)
        except OverflowError as exc:
            raise HTTPException(status_code=409, detail=str(exc)) from exc
        except ValueError as exc:
            raise HTTPException(status_code=400, detail=str(exc)) from exc
        except Exception as exc:
            logger.exception("ai train enqueue failed")
            raise HTTPException(status_code=500, detail=str(exc)) from exc

    @app.get("/internal/ai/train/status", dependencies=[Depends(verify_internal_token)])
    def internal_ai_train_status_all() -> dict[str, Any]:
        return {
            "ok": True,
            "active": ai_service.active_train_info(),
            "workers": ai_service.worker_health(),
        }

    @app.get("/internal/ai/train/{model_id}", dependencies=[Depends(verify_internal_token)])
    def internal_ai_train_status_one(model_id: int) -> dict[str, Any]:
        """지정 모델의 학습 진행/완료 결과를 반환한다."""
        return ai_service.get_train_status(model_id)

    @app.post("/internal/ai/train/{model_id}/cancel", dependencies=[Depends(verify_internal_token)])
    def internal_ai_train_cancel(model_id: int, body: dict[str, Any] | None = None) -> dict[str, Any]:
        file_key = (body or {}).get("fileKey")
        try:
            return ai_service.cancel_train(model_id, file_key=file_key)
        except Exception as exc:
            logger.exception("ai train cancel failed")
            raise HTTPException(status_code=500, detail=str(exc)) from exc

    @app.delete("/internal/ai/models/{file_key}", dependencies=[Depends(verify_internal_token)])
    def internal_ai_delete_model(file_key: str) -> dict[str, Any]:
        try:
            return ai_service.delete_model_files(file_key)
        except ValueError as exc:
            raise HTTPException(status_code=400, detail=str(exc)) from exc
        except Exception as exc:
            logger.warning("model file delete warning (%s): %s", file_key, exc)
            return {"ok": False, "fileKey": file_key, "error": str(exc)}

    @app.post("/internal/ai/models/cleanup", dependencies=[Depends(verify_internal_token)])
    def internal_ai_cleanup_orphans(body: dict[str, Any]) -> dict[str, Any]:
        """Spring이 전달한 DB 유효 `fileKey` 목록 외의 고아·임시 모델 파일을 정리한다."""
        valid = (body or {}).get("validFileKeys") or []
        return ai_service.cleanup_orphans([str(k) for k in valid])

    return app


if __name__ == "__main__":
    import uvicorn

    uvicorn.run("app.main:create_app", factory=True, host="0.0.0.0", port=8000, workers=1)
