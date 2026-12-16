"""초음파 AI 수동·자동 추론, 비동기 학습, 고아 모델 정리 오케스트레이션 서비스.

역할 및 책임:
- 추론 서브프로세스 풀(`pool_infer`)과 학습 서브프로세스 풀(`pool_train`)의 생명주기·헬스 체크를 관리한다.
- 수동 추론(`infer_manual`)과 자동 추론(`infer_auto_packet`)을 실행하고 결과를 MariaDB `ai_infer`
  (및 자동 추론 시 `device.last_auto_infer_id`)에 직접 기록한다.
- 비동기 학습(`start_train_async`)은 스레드 락으로 동시 실행을 1건으로 제한하며, 완료·실패·취소 시
  `ai_model` 상태와 모델 파일(`.ckpt`, `_prototype.npy`)을 일관되게 동기화한다.
- 기동 시 `startup_cleanup()`으로 기본 모델 시드 복사, 중단된 고아 `training` 행 `failed` 전환,
  DB에 없는 고아 모델 파일 정리를 수행한다.

주요 연동 대상:
- `app.main`(`/internal/ai/*`), `app.workers.auto_infer_worker`, `app.ai.worker_pool`,
  `app.db.Database`, `app.storage.ModelStorage`, `app.decode.decode_ultrasonic_hex`.
"""

from __future__ import annotations

import json
import logging
import threading
import time
from typing import Any

import numpy as np

from app.ai.worker_pool import MockWorkerPool, WorkerPool
from app.config import Settings
from app.db import Database
from app.decode import decode_ultrasonic_hex
from app.storage import DEFAULT_MODEL_KEY, ModelStorage

logger = logging.getLogger("sensor_compute_ai.ai_service")

MIN_TRAIN_PACKETS = 5
MAX_TRAIN_PACKETS = 500


def _spectrum_to_signal_text(sensor_hex: str) -> str:
    """초음파 H 프레임 HEX를 디코드해 워커 프로토콜용 파이프(`|`) 구분 320빈 문자열로 직렬화한다."""
    samples, _freq, _meta = decode_ultrasonic_hex(sensor_hex)
    return "|".join(format(float(v), ".9g") for v in samples)


class AiService:
    """초음파 AI 추론·학습·고아 정리 총괄 서비스."""

    def __init__(self, settings: Settings, db: Database, storage: ModelStorage) -> None:
        """설정(`use_mock_ai`, `run_api`)에 따라 실제 서브프로세스 풀 또는 Mock 풀을 초기화한다."""
        self.settings = settings
        self.db = db
        self.storage = storage

        if settings.use_mock_ai:
            self.pool_infer: Any = MockWorkerPool("infer", pool_size=settings.infer_workers)
            self.pool_train: Any = MockWorkerPool("train", pool_size=settings.train_workers) if settings.run_api else None
        else:
            self.pool_infer = WorkerPool(
                "app.ai.worker_infer",
                pool_size=settings.infer_workers,
                timeout=settings.infer_timeout_s,
            )
            self.pool_train = (
                WorkerPool(
                    "app.ai.worker_train",
                    pool_size=settings.train_workers,
                    timeout=settings.train_timeout_s,
                )
                if settings.run_api
                else None
            )

        self._train_lock = threading.Lock()
        self._active_train: dict[str, Any] | None = None

    def startup_cleanup(self) -> dict[str, Any]:
        """기동 시 기본 모델 시드 복사, 고아 training 행 failed 전환, 고아 모델 파일 정리."""
        self.storage.seed_default_model()
        orphan_rows: list[dict[str, Any]] = []
        orphan_files: list[str] = []
        try:
            # 이전 프로세스 비정상 종료로 training 상태에 남은 행을 failed로 전환하고 반쪽 파일을 정리한다.
            orphan_rows = self.db.fail_orphan_training_models()
            if orphan_rows:
                logger.warning("Marked %d orphan training models as failed", len(orphan_rows))
                for row in orphan_rows:
                    fk = str(row.get("file_key") or "")
                    if fk and fk != DEFAULT_MODEL_KEY:
                        try:
                            self.storage.delete_model_files(fk)
                        except Exception:
                            pass
            valid_keys = self.db.list_all_model_file_keys()
            orphan_files = self.storage.cleanup_orphans(valid_keys)
        except Exception as exc:
            logger.warning("Startup orphan cleanup skipped (DB unavailable): %s", exc)
        return {"orphan_training_count": len(orphan_rows), "orphan_files_removed": orphan_files}

    def shutdown(self) -> None:
        """종료 시 추론 및 학습 워커 풀의 모든 서브프로세스를 정리한다."""
        if self.pool_infer is not None:
            self.pool_infer.shutdown()
        if self.pool_train is not None:
            self.pool_train.shutdown()

    def worker_health(self) -> dict[str, Any]:
        """추론/학습 워커 풀별 생존 수(`alive`)와 전체 슬롯 수(`total`)를 반환한다."""
        infer_info = {
            "alive": self.pool_infer.alive_count() if self.pool_infer else 0,
            "total": self.pool_infer.total_count() if self.pool_infer else 0,
        }
        train_info = {
            "alive": self.pool_train.alive_count() if self.pool_train else 0,
            "total": self.pool_train.total_count() if self.pool_train else 0,
        }
        return {"infer_workers": infer_info, "train_workers": train_info}

    def active_train_info(self) -> dict[str, Any] | None:
        """현재 실행 중인 학습 작업의 `modelId`, `fileKey`, 경과 시간(초)을 반환한다(없으면 `None`)."""
        with self._train_lock:
            if self._active_train is None:
                return None
            job = self._active_train
            return {
                "modelId": job["model_id"],
                "fileKey": job["file_key"],
                "elapsedSeconds": round(time.monotonic() - job["started_monotonic"], 1),
            }

    # ---------------- 수동 추론 (compute-ai가 ai_infer 직접 INSERT) ----------------
    def infer_manual(self, model_id: int, packet_id: int, created_by: int | None = None) -> dict[str, Any]:
        """지정된 `ready` 상태 모델과 초음파 패킷으로 수동 추론을 실행하고 `ai_infer`에 저장한다.

        Args:
            model_id: `ai_model.id`.
            packet_id: `packet.id` (`ULTRASONIC` 타입이어야 함).
            created_by: 요청 사용자 ID(선택).

        Returns:
            생성된 `inferId`, 이상 점수(`score`), 임계치(`threshold`), 이상 여부(`anomaly`)를 포함한 응답 딕셔너리.
        """
        model = self.db.get_ai_model(int(model_id))
        if model is None:
            raise LookupError(f"모델을 찾을 수 없습니다: modelId={model_id}")
        if str(model["status"]) != "ready":
            raise ValueError(f"사용할 수 없는 모델 상태입니다: {model['status']}")
        packet = self.db.fetch_packet_by_id(int(packet_id))
        if packet is None:
            raise LookupError(f"패킷을 찾을 수 없습니다: packetId={packet_id}")
        if str(packet["sensor_type"]).upper() != "ULTRASONIC":
            raise ValueError("초음파 패킷만 추론할 수 있습니다")

        file_key = str(model["file_key"])
        signal_text = _spectrum_to_signal_text(packet["sensor_data_hex"])
        res = self.pool_infer.process({
            "location": file_key,
            "sensorData": signal_text,
            "url": str(self.storage.local_dir()),
        })
        if not res.get("ok"):
            raise RuntimeError(f"AI 추론 실패: {res.get('error')}")

        score = float(res["score"])
        threshold = None if model["threshold"] is None else float(model["threshold"])
        anomaly = bool(threshold is not None and score >= threshold)
        infer_id = self.db.insert_ai_infer(
            packet_id=int(packet["id"]),
            model_id=int(model["id"]),
            model_name=str(model["name"]),
            mac=str(packet["mac"]),
            source="manual",
            score=score,
            threshold=threshold,
            anomaly=anomaly,
            created_by=created_by,
        )
        return {
            "ok": True,
            "inferId": infer_id,
            "modelId": int(model["id"]),
            "modelName": str(model["name"]),
            "packetId": int(packet["id"]),
            "mac": str(packet["mac"]),
            "score": score,
            "threshold": threshold,
            "anomaly": anomaly,
        }

    # ---------------- 자동 추론 (auto_infer_worker 호출 -> ai_infer + device.last_auto_infer_id) ----------------
    def infer_auto_packet(self, packet_row: dict[str, Any]) -> dict[str, Any] | None:
        """`AutoInferWorker`가 전달한 초음파 패킷 1건에 대해 장치 활성 모델로 자동 추론을 수행한다.

        미등록 장치(`display_name` 비어 있음), 장치 자동추론 OFF, 모델 미준비/파일 누락 시 `None`으로 건너뛴다.
        """
        if str(packet_row.get("sensor_type") or "").upper() != "ULTRASONIC":
            return None
        mac = str(packet_row["mac"]).strip().upper()
        dev = self.db.get_device_for_auto_infer(mac)
        # 이름이 부여된 등록 장치이면서 auto_infer_enabled=True인 경우만 자동 추론 대상이다.
        if dev is None or not str(dev.get("display_name") or "").strip():
            return None
        if not bool(dev.get("auto_infer_enabled", True)):
            return None

        # 장치별 지정 모델(active_model_id)이 없으면 기본 모델(default)을 사용한다.
        active_model_id = dev.get("active_model_id")
        if active_model_id is None:
            model = self.db.get_default_ai_model()
        else:
            model = self.db.get_ai_model(int(active_model_id))
            if model is None or str(model["status"]) != "ready":
                return None
        if model is None:
            return None

        file_key = str(model["file_key"])
        st = self.storage.file_status(file_key)
        if not st["file_ok"] and file_key != DEFAULT_MODEL_KEY:
            # 전용 모델 파일이 없더라도 기본 모델 폴백 방지 (resolve_model_pair 일관성 유지)
            logger.warning("Model files missing for file_key=%s (mac=%s), skipping", file_key, mac)
            return None
        if not self.storage.file_status(file_key)["file_ok"] and not self.storage.file_status(DEFAULT_MODEL_KEY)["file_ok"]:
            logger.warning("Default model files missing, skipping auto-infer for packet=%s", packet_row["id"])
            return None

        signal_text = _spectrum_to_signal_text(packet_row["sensor_data_hex"])
        res = self.pool_infer.process({
            "location": file_key,
            "sensorData": signal_text,
            "url": str(self.storage.local_dir()),
        })
        if not res.get("ok"):
            raise RuntimeError(f"자동 추론 오류(packet={packet_row['id']}): {res.get('error')}")

        score = float(res["score"])
        threshold = None if model["threshold"] is None else float(model["threshold"])
        anomaly = bool(threshold is not None and score >= threshold)
        infer_id = self.db.insert_ai_infer(
            packet_id=int(packet_row["id"]),
            model_id=int(model["id"]),
            model_name=str(model["name"]),
            mac=mac,
            source="auto",
            score=score,
            threshold=threshold,
            anomaly=anomaly,
            created_by=None,
        )
        return {
            "inferId": infer_id,
            "packetId": int(packet_row["id"]),
            "mac": mac,
            "modelId": int(model["id"]),
            "score": score,
            "threshold": threshold,
            "anomaly": anomaly,
        }

    # ---------------- 비동기 모델 학습 (202 Accepted, compute-ai가 ai_model 직접 갱신) ----------------
    def start_train_async(
        self,
        model_id: int,
        packet_ids: list[int],
        params: dict[str, Any] | None = None,
    ) -> dict[str, Any]:
        """비동기 초음파 모델 학습 작업을 검증 후 백그라운드 스레드로 접수한다(단일 학습 동시 제한).

        Raises:
            ValueError: 패킷 수(5~500건) 위반 또는 `default` 모델 덮어쓰기 시도 시.
            LookupError: `ai_model` 행 미존재 시.
            OverflowError: 이미 다른 학습 작업이 실행 중일 때(HTTP 409 변환).
        """
        if self.pool_train is None:
            raise RuntimeError("이 인스턴스는 학습 워커를 지원하지 않습니다(COMPUTE_ROLE 확인)")

        clean_ids = list(dict.fromkeys(int(pid) for pid in (packet_ids or [])))
        if not (MIN_TRAIN_PACKETS <= len(clean_ids) <= MAX_TRAIN_PACKETS):
            raise ValueError(f"학습 패킷은 {MIN_TRAIN_PACKETS}~{MAX_TRAIN_PACKETS}건이어야 합니다 (현재 {len(clean_ids)}건)")

        model = self.db.get_ai_model(int(model_id))
        if model is None:
            raise LookupError(f"ai_model 행을 찾을 수 없습니다: modelId={model_id}")
        file_key = str(model["file_key"])
        if file_key == DEFAULT_MODEL_KEY:
            raise ValueError("기본 모델(default)은 덮어써서 학습할 수 없습니다")

        merged_params = {}
        try:
            stored_params = json.loads(model["params"]) if isinstance(model.get("params"), str) else (model.get("params") or {})
            if isinstance(stored_params, dict):
                merged_params.update(stored_params)
        except Exception:
            pass
        if isinstance(params, dict):
            merged_params.update(params)

        # 스레드 락으로 동시 학습을 1건으로 제한하고 취소 이벤트를 등록한다.
        with self._train_lock:
            if self._active_train is not None:
                raise OverflowError(f"이미 다른 학습이 진행 중입니다 (modelId={self._active_train['model_id']})")
            cancel_ev = threading.Event()
            job = {
                "model_id": int(model_id),
                "file_key": file_key,
                "packet_ids": clean_ids,
                "params": merged_params,
                "started_monotonic": time.monotonic(),
                "cancel_event": cancel_ev,
            }
            self._active_train = job

        t = threading.Thread(target=self._run_train_job, args=(job,), name=f"ai-train-{model_id}", daemon=True)
        t.start()
        return {"ok": True, "accepted": True, "modelId": int(model_id), "fileKey": file_key}

    def _run_train_job(self, job: dict[str, Any]) -> None:
        """백그라운드 학습 스레드 본체: DB 패킷 조회 -> `pool_train` 실행 -> 결과 DB 반영(`ready`/`failed`/`canceled`)."""
        model_id = job["model_id"]
        file_key = job["file_key"]
        params = job["params"]
        started = job["started_monotonic"]
        cancel_ev: threading.Event = job["cancel_event"]
        try:
            rows = self.db.fetch_packets_by_ids(job["packet_ids"])
            signals: list[str] = []
            for row in rows:
                if str(row["sensor_type"]).upper() != "ULTRASONIC":
                    continue
                signals.append(_spectrum_to_signal_text(row["sensor_data_hex"]))
            if len(signals) < MIN_TRAIN_PACKETS:
                raise ValueError(f"유효한 초음파 학습 데이터가 부족합니다 ({len(signals)}건)")

            if cancel_ev.is_set():
                self._cleanup_canceled(model_id, file_key)
                return

            payload = {
                "location": file_key,
                "sensorData": signals,
                "saveUrl": str(self.storage.local_dir()),
                "nFilters": params.get("filters", params.get("nFilters", 20)),
                "nSupport": params.get("support", params.get("nSupport", 5)),
                "nQuery": params.get("query", params.get("nQuery", 8)),
                "lr": params.get("lr", 5.0e-05),
                "epochs": params.get("epochs", 20),
            }
            res = self.pool_train.process(payload)
            elapsed = round(time.monotonic() - started, 2)

            if cancel_ev.is_set() or res.get("cancelled"):
                self._cleanup_canceled(model_id, file_key)
                return

            if not res.get("ok"):
                try:
                    self.storage.delete_model_files(file_key)
                except Exception:
                    pass
                self.db.mark_ai_model_failed(model_id, str(res.get("error") or "학습 실패"), train_seconds=elapsed)
                return

            self.db.mark_ai_model_ready(
                model_id,
                sample_count=len(signals),
                score_min=float(res["min"]),
                score_max=float(res["max"]),
                score_mean=float(res["mean"]),
                threshold=float(res["threshold"]),
                train_scores=list(res.get("scores") or []),
                train_seconds=elapsed,
            )
            logger.info("AI model training completed: modelId=%s file_key=%s threshold=%.6g (%.1fs)", model_id, file_key, res["threshold"], elapsed)
        except Exception as exc:
            elapsed = round(time.monotonic() - started, 2)
            logger.exception("AI model training failed: modelId=%s", model_id)
            try:
                self.storage.delete_model_files(file_key)
            except Exception:
                pass
            if cancel_ev.is_set():
                self.db.mark_ai_model_canceled(model_id)
            else:
                self.db.mark_ai_model_failed(model_id, str(exc), train_seconds=elapsed)
        finally:
            with self._train_lock:
                if self._active_train is job:
                    self._active_train = None

    def _cleanup_canceled(self, model_id: int, file_key: str) -> None:
        """취소된 학습의 잔여 모델 파일을 삭제하고 DB 상태를 `canceled`로 전환한다."""
        try:
            self.storage.delete_model_files(file_key)
        except Exception:
            pass
        self.db.mark_ai_model_canceled(model_id)

    def cancel_train(self, model_id: int) -> dict[str, Any]:
        """지정 모델의 진행 중 학습 워커를 즉시 강제 종료하고 파일 정리 및 `canceled` 처리를 수행한다."""
        target_id = int(model_id)
        file_key = ""
        cancelled_worker = False
        with self._train_lock:
            job = self._active_train
            if job is not None and job["model_id"] == target_id:
                job["cancel_event"].set()
                file_key = job["file_key"]

        if file_key and self.pool_train is not None:
            cancelled_worker = bool(self.pool_train.cancel(file_key))
            try:
                self.storage.delete_model_files(file_key)
            except Exception:
                pass
        else:
            row = self.db.get_ai_model(target_id)
            if row is not None:
                file_key = str(row["file_key"])
                if file_key != DEFAULT_MODEL_KEY:
                    try:
                        self.storage.delete_model_files(file_key)
                    except Exception:
                        pass

        self.db.mark_ai_model_canceled(target_id)
        return {"ok": True, "modelId": target_id, "cancelled": cancelled_worker or bool(file_key)}

    def delete_model_files(self, file_key: str) -> dict[str, Any]:
        """스토리지에서 지정 `file_key`의 모델 파일(`.ckpt`, `_prototype.npy`, `.tmp`)을 삭제한다."""
        removed = self.storage.delete_model_files(file_key)
        return {"ok": True, "fileKey": file_key, "removed": removed}
