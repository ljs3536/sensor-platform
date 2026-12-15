"""sensor-ingestor 내부 HTTP API 서버 (FastAPI, 포트 8100, X-Internal-Token 인증)."""

from __future__ import annotations

import hmac
import logging
from contextlib import asynccontextmanager
from typing import Any

from fastapi import Depends, FastAPI, Header, HTTPException, Query
from fastapi.responses import JSONResponse

from app.commands import (
    build_vibration_config,
    checked_sensor_type,
    command_text,
    custom_profile,
    subscribe_qos,
    ultrasonic_config,
)
from app.config import Settings
from app.csv_importer import CsvImportJob
from app.csv_writer import CsvWriter
from app.db_writer import DbWriter
from app.decode import ADXL_PROFILE_LABELS, PIEZO_PROFILE_LABELS
from app.ingestor_service import IngestorService
from app.spool import SpoolStore

logging.basicConfig(
    level=logging.INFO,
    format="%(asctime)s %(levelname)s [%(name)s] %(message)s",
)


def create_app(settings: Settings | None = None) -> FastAPI:
    cfg = settings or Settings.from_env()
    spool = SpoolStore(cfg.spool_dir)
    csv_writer = CsvWriter(cfg.csv_dir)
    service_holder: dict[str, Any] = {}

    def _on_db_log(level: str, mac: str, text: str) -> None:
        svc: IngestorService | None = service_holder.get("service")
        if svc is not None:
            svc.log(text, mac=mac, level=level)

    db_writer = DbWriter(cfg, spool, on_log=_on_db_log)
    service = IngestorService(cfg, db_writer, csv_writer)
    service_holder["service"] = service
    csv_importer = CsvImportJob(db_writer, cfg.csv_dir)

    @asynccontextmanager
    async def lifespan(_app: FastAPI):
        service.startup()
        try:
            yield
        finally:
            service.shutdown()

    app = FastAPI(title="sensor-ingestor", version="1.0.0", lifespan=lifespan)
    app.state.settings = cfg
    app.state.spool = spool
    app.state.db_writer = db_writer
    app.state.csv_writer = csv_writer
    app.state.service = service
    app.state.csv_importer = csv_importer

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
        body = service.health_ready()
        status_code = 200 if body["ok"] else 503
        return JSONResponse(status_code=status_code, content=body)

    # ---------------- 내부 HTTP API (X-Internal-Token 필수) ----------------
    @app.get("/internal/ingestor/state", dependencies=[Depends(verify_internal_token)])
    def internal_state(device: str = Query(default="")) -> dict[str, Any]:
        return service.state(device=device)

    @app.post("/internal/ingestor/connect", dependencies=[Depends(verify_internal_token)])
    def internal_connect(body: dict[str, Any]) -> dict[str, Any]:
        host = str(body.get("host") or "127.0.0.1").strip()
        raw_port = body.get("port")
        try:
            port = 1883 if raw_port in (None, "") else int(raw_port)
            topic = str(body.get("topic") or "V/#,D/#").strip()
            csv_enabled = bool(body.get("csv_enabled", True))
            qos = subscribe_qos(body.get("qos"))
            service.connect_mqtt(host, port, topic, csv_enabled=csv_enabled, qos=qos, origin="manual")
        except Exception as exc:
            raise HTTPException(status_code=400, detail=str(exc)) from exc
        warning = service.remember_connection(host, port, topic, on=True, csv=csv_enabled, qos=qos)
        out = service.state()
        out["warning"] = warning
        return out

    @app.post("/internal/ingestor/disconnect", dependencies=[Depends(verify_internal_token)])
    def internal_disconnect() -> dict[str, Any]:
        service.disconnect()
        warning = service.remember_connection(service.host, service.port, service.topic, on=False)
        service.log("연결 해제")
        out = service.state()
        out["warning"] = warning
        return out

    @app.post("/internal/ingestor/logs/clear", dependencies=[Depends(verify_internal_token)])
    def internal_logs_clear() -> dict[str, bool]:
        service.clear_logs()
        return {"ok": True}

    @app.post("/internal/ingestor/command", dependencies=[Depends(verify_internal_token)])
    def internal_command(body: dict[str, Any]) -> dict[str, Any]:
        try:
            return service.execute_command(body)
        except Exception as exc:
            raise HTTPException(status_code=400, detail=str(exc)) from exc

    @app.post("/internal/ingestor/command/preview", dependencies=[Depends(verify_internal_token)])
    def internal_command_preview(body: dict[str, Any]) -> dict[str, Any]:
        try:
            sensor = str(body.get("sensorType") or body.get("sensor") or "ADXL").strip().upper()
            if sensor == "ULTRASONIC":
                payload = ultrasonic_config(
                    body.get("ultra_mode"),
                    body.get("ultra_commpath", "0"),
                    body.get("ultra_period", "600"),
                )
                note = "초음파 MODE 명령 · 최대 100대 다중 MAC 병렬 전송"
            else:
                period = body.get("period")
                if period is None:
                    period = 1
                labels = ADXL_PROFILE_LABELS if sensor == "ADXL" else PIEZO_PROFILE_LABELS
                profile: str | tuple[str, str] = body.get("profile") or labels[-1]
                if body.get("custom"):
                    profile = custom_profile(sensor, body.get("custom_rate"), body.get("custom_count"))
                code = checked_sensor_type(sensor, body.get("sensor_type"))
                payload = build_vibration_config(
                    sensor,
                    period,
                    profile,
                    sensor_type=code,
                    g_range=body.get("g_range") or "16",
                    piezo_gain=body.get("piezo_gain") if body.get("piezo_gain") is not None else "30",
                )
                note = "collection(3/4): 장시간 측정으로 배터리 소모가 늘 수 있습니다" if code in ("3", "4") else ""
            text = command_text(payload)
        except Exception as exc:
            raise HTTPException(status_code=400, detail=str(exc)) from exc
        return {"payload": payload, "bytes": len(text.encode("utf-8")) + 1, "note": note}

    @app.post("/internal/ingestor/reload-config", dependencies=[Depends(verify_internal_token)])
    def internal_reload_config() -> dict[str, Any]:
        cfg_loaded = service.reload_ultrasonic_db_config()
        service.log("초음파 dB 보정 설정 리로드 완료")
        return {"ok": True, "ultrasonic_db": cfg_loaded}

    @app.get("/internal/ingestor/import/csv/status", dependencies=[Depends(verify_internal_token)])
    def internal_csv_import_status() -> dict[str, Any]:
        return csv_importer.state()

    @app.post("/internal/ingestor/import/csv", dependencies=[Depends(verify_internal_token)])
    def internal_csv_import_start() -> dict[str, Any]:
        started = csv_importer.start()
        if not started:
            raise HTTPException(status_code=409, detail="CSV 가져오기가 이미 진행 중입니다.")
        return {"ok": True, "started": True, "status": csv_importer.state()}

    return app


if __name__ == "__main__":
    import uvicorn

    uvicorn.run("app.main:create_app", factory=True, host="0.0.0.0", port=8100)
