"""sensor-ingestor 내부 HTTP API 서버 모듈 (FastAPI, 포트 8100, `X-Internal-Token` 인증).

역할 및 책임:
- `Settings`, `SpoolStore`, `CsvWriter`, `DbWriter`, `IngestorService`, `CsvImportJob`을 조립하고
  FastAPI `lifespan`으로 기동 초기화(`startup`) 및 우아한 종료(`shutdown`)를 관리한다.
- Kubernetes `livenessProbe`/`readinessProbe`용 헬스 엔드포인트(`/health/live`, `/health/ready`)와
  Spring 백엔드 전용 내부 제어·조회 API(`/internal/ingestor/*`)를 제공한다.

주요 연동 대상:
- FastAPI / Uvicorn, Spring 백엔드(`X-Internal-Token` 호출자), `app.ingestor_service`,
  `app.db_writer`, `app.csv_writer`, `app.csv_importer`, `app.spool`, `app.commands`.
"""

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
from app.live_push import LivePusher
from app.spool import SpoolStore

logging.basicConfig(
    level=logging.INFO,
    format="%(asctime)s %(levelname)s [%(name)s] %(message)s",
)


def create_app(settings: Settings | None = None) -> FastAPI:
    """의존 컴포넌트를 조립하고 내부 API 라우트가 등록된 FastAPI 애플리케이션을 생성한다.

    Args:
        settings: 테스트나 커스텀 실행 시 주입할 `Settings` 객체. None이면 `Settings.from_env()` 사용.

    Returns:
        `app.state`에 핵심 컴포넌트가 바인딩된 `FastAPI` 인스턴스.

    Side Effects:
        `SpoolStore`, `CsvWriter`, `DbWriter`의 백그라운드 스레드 및 디렉터리를 초기화한다.
    """
    cfg = settings or Settings.from_env()
    spool = SpoolStore(cfg.spool_dir)
    csv_writer = CsvWriter(cfg.csv_dir)
    # DbWriter 생성 시점에는 IngestorService가 아직 생성 전이므로 지연 참조 홀더로 로그 콜백 연결
    service_holder: dict[str, Any] = {}

    def _on_db_log(level: str, mac: str, text: str) -> None:
        """DbWriter의 장애·복구·스풀 재적재 로그를 IngestorService 구조화 로그 버퍼로 전달한다."""
        svc: IngestorService | None = service_holder.get("service")
        if svc is not None:
            svc.log(text, mac=mac, level=level)

    db_writer = DbWriter(cfg, spool, on_log=_on_db_log)
    live = LivePusher(cfg.spring_internal_url, cfg.internal_token)
    service = IngestorService(cfg, db_writer, csv_writer, live=live)
    service_holder["service"] = service
    csv_importer = CsvImportJob(db_writer, cfg.csv_dir)

    @asynccontextmanager
    async def lifespan(_app: FastAPI):
        """FastAPI 서버 기동 시 자동 연결/설정을 로드하고 종료 시 MQTT·CSV·DB 큐를 안전 종료한다."""
        live.start()
        service.startup()
        try:
            yield
        finally:
            service.shutdown()
            live.stop()

    app = FastAPI(title="sensor-ingestor", version="1.0.0", lifespan=lifespan)
    app.state.settings = cfg
    app.state.spool = spool
    app.state.db_writer = db_writer
    app.state.csv_writer = csv_writer
    app.state.service = service
    app.state.live = live
    app.state.csv_importer = csv_importer

    def verify_internal_token(x_internal_token: str | None = Header(default=None, alias="X-Internal-Token")) -> None:
        """내부 API 요청의 `X-Internal-Token` 헤더를 상수 시간 비교(`hmac.compare_digest`)로 검증한다."""
        if not cfg.internal_token:
            return
        if not x_internal_token or not hmac.compare_digest(x_internal_token, cfg.internal_token):
            raise HTTPException(status_code=401, detail="유효하지 않은 X-Internal-Token 입니다.")

    # ---------------- 헬스 프로브 (K8s livenessProbe / readinessProbe) ----------------
    @app.get("/health/live")
    def health_live() -> dict[str, bool]:
        """프로세스 생존 여부(livenessProbe)를 반환한다."""
        return {"ok": True}

    @app.get("/health/ready")
    def health_ready():
        """서비스 준비 상태(readinessProbe)를 반환한다. DB 쓰기 스레드가 살아있으면 200, 아니면 503."""
        body = service.health_ready()
        status_code = 200 if body["ok"] else 503
        return JSONResponse(status_code=status_code, content=body)

    # ---------------- 내부 HTTP API (X-Internal-Token 필수) ----------------
    @app.get("/internal/ingestor/state", dependencies=[Depends(verify_internal_token)])
    def internal_state(device: str = Query(default="")) -> dict[str, Any]:
        """실시간 모니터링 상태·최신 스펙트럼/진동 프레임·장비 통계·구조화 로그 스냅샷을 반환한다."""
        return service.state(device=device)

    @app.post("/internal/ingestor/connect", dependencies=[Depends(verify_internal_token)])
    def internal_connect(body: dict[str, Any]) -> dict[str, Any]:
        """수동 MQTT 브로커 연결을 수행하고 자동 재접속 설정(`app_setting.mqtt`)을 DB에 저장한다."""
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
        """현재 MQTT 연결을 해제하고 자동 연결 플래그(`auto=False`)를 DB에 반영한다."""
        service.disconnect()
        warning = service.remember_connection(service.host, service.port, service.topic, on=False)
        service.log("연결 해제")
        out = service.state()
        out["warning"] = warning
        return out

    @app.post("/internal/ingestor/logs/clear", dependencies=[Depends(verify_internal_token)])
    def internal_logs_clear() -> dict[str, bool]:
        """메모리 구조화 로그 링버퍼를 비운다."""
        service.clear_logs()
        return {"ok": True}

    @app.post("/internal/ingestor/command", dependencies=[Depends(verify_internal_token)])
    def internal_command(body: dict[str, Any]) -> dict[str, Any]:
        """단일/다중 MAC(최대 100대) 센서 제어 명령을 MQTT로 병렬 발행하고 MAC별 PUBACK 결과를 반환한다."""
        try:
            return service.execute_command(body)
        except Exception as exc:
            raise HTTPException(status_code=400, detail=str(exc)) from exc

    @app.post("/internal/ingestor/command/preview", dependencies=[Depends(verify_internal_token)])
    def internal_command_preview(body: dict[str, Any]) -> dict[str, Any]:
        """실제 MQTT 발행 없이 전송될 센서 명령 JSON, CR 포함 바이트 크기, 주의 문구를 미리보기 생성한다."""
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

    @app.get("/internal/ingestor/quarantine", dependencies=[Depends(verify_internal_token)])
    def internal_quarantine(limit: int = Query(default=20, ge=1, le=100)) -> dict[str, Any]:
        """`quarantine/` 격리 파일 건수·크기·작업 종류별 건수와 최근 격리 레코드를 읽기 전용으로 반환한다."""
        out = spool.quarantine_summary(limit)
        out["retentionDays"] = cfg.quarantine_retention_days
        return out

    @app.get("/internal/ingestor/import/csv/status", dependencies=[Depends(verify_internal_token)])
    def internal_csv_import_status() -> dict[str, Any]:
        """백그라운드 CSV 가져오기 작업의 진행률·결과 및 폴더 스캔 현황을 반환한다."""
        return csv_importer.state()

    @app.post("/internal/ingestor/import/csv", dependencies=[Depends(verify_internal_token)])
    def internal_csv_import_start() -> dict[str, Any]:
        """`/data/csv` 일괄 가져오기 백그라운드 작업을 시작한다(이미 실행 중이면 HTTP 409)."""
        started = csv_importer.start()
        if not started:
            raise HTTPException(status_code=409, detail="CSV 가져오기가 이미 진행 중입니다.")
        return {"ok": True, "started": True, "status": csv_importer.state()}

    return app


if __name__ == "__main__":
    import uvicorn

    uvicorn.run("app.main:create_app", factory=True, host="0.0.0.0", port=8100)
