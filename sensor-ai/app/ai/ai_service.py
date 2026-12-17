"""DB 미접근 순수 AI 추론·학습·모델 파일 관리 서비스 (Phase D3/D4).

역할 및 책임:
- 추론 서브프로세스 풀(`pool_infer`)과 학습 서브프로세스 풀(`pool_train`)을 격리 관리한다.
- Java(`backend-spring`)가 전처리한 특징 배열(`features: list[float]` 또는 파이프 구분 `signalText`)을 받아
  추론 점수 또는 학습 모델 파일·통계만 반환한다. MariaDB에는 전혀 접근하지 않는다.
- 비동기 학습은 스레드 락으로 1건 동시 실행으로 제한하고, 완료·실패·취소 결과는 인메모리 결과 캐시
  (`_results`)에 보관해 Spring이 `GET /internal/ai/train/{model_id}`로 조회·DB 반영할 수 있게 한다.
"""

from __future__ import annotations

import logging
import threading
import time
from typing import Any

from app.ai.worker_pool import MockWorkerPool, WorkerPool
from app.config import Settings
from app.storage import DEFAULT_MODEL_KEY, ModelStorage, validate_file_key

logger = logging.getLogger("sensor_ai.ai_service")

MIN_TRAIN_SAMPLES = 5
MAX_TRAIN_SAMPLES = 500
MAX_RESULT_HISTORY = 128
ARCH_ULTRA = "ultra_cnn_protonet"
ARCH_VIB = "vib_protonet"
ARCH_ULTRA_HOKO = "ultra_hoko"
ARCH_VIB_HOKO = "vib_hoko"
ENGINES = (ARCH_ULTRA, ARCH_VIB, ARCH_ULTRA_HOKO, ARCH_VIB_HOKO)
# 채널 묶음 입력([샘플][채널][값])을 쓰는 구조. 초음파 ProtoNet만 기존 320점 문자열 입력이다.
CHANNEL_ARCHES = (ARCH_VIB, ARCH_ULTRA_HOKO, ARCH_VIB_HOKO)
# 워커 풀 자체의 일시 오류(재시도하면 될 수 있음). 그 밖의 워커 오류는 입력·모델 문제로 본다.
_TRANSIENT_ERRORS = ("TIMEOUT", "WORKER_DIED", "WORKER_WRITE_FAILED", "BUSY", "CANCELLED")


def _to_signal_text(item: Any) -> str:
    """특징 배열(`list[float]`) 또는 기존 파이프(`|`) 문자열을 워커 프로토콜 문자열로 변환한다."""
    if isinstance(item, str):
        text = item.strip()
        if not text:
            raise ValueError("비어 있는 특징 문자열입니다")
        return text
    if isinstance(item, (list, tuple)):
        if not item:
            raise ValueError("비어 있는 특징 배열입니다")
        return "|".join(format(float(v), ".9g") for v in item)
    raise ValueError("특징 입력은 float 배열 또는 문자열이어야 합니다")


def _is_channel_sample(item: Any) -> bool:
    """진동 특징 1건(`[[채널1 빈...], [채널2 빈...]]`) 여부."""
    return isinstance(item, (list, tuple)) and bool(item) and all(isinstance(r, (list, tuple)) for r in item)


def _to_vib_sample(item: Any, n_channels: int | None = None) -> list[list[float]]:
    """진동 특징 1건을 `[채널][빈]` float 목록으로 검증한다(빈 값·비수치 거부)."""
    if not _is_channel_sample(item):
        raise ValueError("진동 특징은 [[채널별 값...], ...] 형식이어야 합니다")
    if n_channels is not None and len(item) != n_channels:
        raise ValueError(f"진동 특징은 채널 {n_channels}개여야 합니다 (현재 {len(item)}개)")
    out = []
    for row in item:
        if not row:
            raise ValueError("비어 있는 진동 채널 특징입니다")
        out.append([float(v) for v in row])
    return out


class AiService:
    """DB 미접근 순수 AI 학습·추론·스토리지 오케스트레이션 서비스."""

    def __init__(self, settings: Settings, storage: ModelStorage) -> None:
        self.settings = settings
        self.storage = storage

        if settings.use_mock_ai:
            self.pool_infer: Any = MockWorkerPool("infer", pool_size=settings.infer_workers)
            self.pool_train: Any = MockWorkerPool("train", pool_size=settings.train_workers)
        else:
            self.pool_infer = WorkerPool(
                "app.ai.worker_infer",
                pool_size=settings.infer_workers,
                timeout=settings.infer_timeout_s,
            )
            self.pool_train = WorkerPool(
                "app.ai.worker_train",
                pool_size=settings.train_workers,
                timeout=settings.train_timeout_s,
            )

        self._train_lock = threading.Lock()
        self._active_train: dict[str, Any] | None = None
        self._results: dict[int, dict[str, Any]] = {}

    def startup_cleanup(self) -> dict[str, Any]:
        """기동 시 기본 모델(`default`) 시드 파일을 원자적으로 복사한다."""
        seeded = self.storage.seed_default_model()
        return {"seeded": seeded}

    def shutdown(self) -> None:
        """종료 시 추론·학습 서브프로세스 풀을 정리한다."""
        if self.pool_infer is not None:
            self.pool_infer.shutdown()
        if self.pool_train is not None:
            self.pool_train.shutdown()

    def worker_health(self) -> dict[str, Any]:
        """추론/학습 워커 풀의 생존·전체 슬롯 수를 반환한다."""
        return {
            "infer_workers": {
                "alive": self.pool_infer.alive_count() if self.pool_infer else 0,
                "total": self.pool_infer.total_count() if self.pool_infer else 0,
            },
            "train_workers": {
                "alive": self.pool_train.alive_count() if self.pool_train else 0,
                "total": self.pool_train.total_count() if self.pool_train else 0,
            },
        }

    def active_train_info(self) -> dict[str, Any] | None:
        """현재 실행 중인 학습 작업 정보를 반환한다(없으면 `None`)."""
        with self._train_lock:
            if self._active_train is None:
                return None
            job = self._active_train
            return {
                "modelId": job["model_id"],
                "fileKey": job["file_key"],
                "elapsedSeconds": round(time.monotonic() - job["started_monotonic"], 1),
            }

    # ---------------- 특징 배열 추론 (단건 · 배치) ----------------
    def infer_features(
        self,
        file_key: str,
        *,
        features: Any = None,
        items: list[Any] | None = None,
    ) -> dict[str, Any]:
        """특징 배열(단건 `features` 또는 배치 `items`)을 지정 모델(`file_key`)로 추론해 점수만 반환한다."""
        key = validate_file_key(file_key)
        st = self.storage.file_status(key)
        if not st["file_ok"]:
            if key == DEFAULT_MODEL_KEY:
                self.storage.seed_default_model()
                st = self.storage.file_status(key)
            if not st["file_ok"]:
                raise FileNotFoundError(f"모델 파일이 없습니다: fileKey={key}")

        batch = items if items is not None else ([features] if features is not None else [])
        if not batch:
            raise ValueError("features 또는 items가 필요합니다")

        scores: list[float] = []
        results: list[dict[str, Any]] = []
        model_dir = str(self.storage.local_dir())
        for raw in batch:
            if _is_channel_sample(raw):
                payload = {"location": key, "arch": ARCH_VIB, "sensorData": _to_vib_sample(raw), "url": model_dir}
            else:
                payload = {"location": key, "sensorData": _to_signal_text(raw), "url": model_dir}
            res = self.pool_infer.process(payload)
            if not res.get("ok"):
                err = str(res.get("error") or "")
                if err.startswith(_TRANSIENT_ERRORS):
                    raise RuntimeError(f"AI 추론 실패: {err}")
                # 입력·모델 불일치(채널 수, 길이 등)는 재시도해도 같으므로 400으로 돌려준다.
                raise ValueError(f"AI 추론 실패: {err}")
            sc = float(res["score"])
            scores.append(sc)
            results.append({"score": sc, "detail": res.get("detail")})

        return {
            "ok": True,
            "fileKey": key,
            "score": scores[0],
            "scores": scores,
            "results": results,
        }

    # ---------------- 비동기 특징 배열 학습 ----------------
    def start_train_features(
        self,
        model_id: int,
        file_key: str,
        features_list: list[Any],
        params: dict[str, Any] | None = None,
        arch: str | None = None,
        channels: list[str] | None = None,
    ) -> dict[str, Any]:
        """특징 배열 목록(5~500건)으로 비동기 모델 학습을 접수한다(단일 실행 제한).

        `arch`가 `vib_protonet`·`ultra_hoko`·`vib_hoko`이면 각 특징은 `[채널][값]`이고 `channels`
        (예: `["X","Y","Z"]`, `["ULTRASONIC"]`)가 채널 이름이다.
        """
        key = validate_file_key(file_key)
        if key == DEFAULT_MODEL_KEY:
            raise ValueError("기본 모델(default)은 덮어써서 학습할 수 없습니다")
        if not isinstance(features_list, list) or not (MIN_TRAIN_SAMPLES <= len(features_list) <= MAX_TRAIN_SAMPLES):
            cnt = len(features_list) if isinstance(features_list, list) else 0
            raise ValueError(f"학습 샘플은 {MIN_TRAIN_SAMPLES}~{MAX_TRAIN_SAMPLES}건이어야 합니다 (현재 {cnt}건)")

        arch = str(arch or ARCH_ULTRA)
        if arch not in ENGINES:
            raise ValueError(f"지원하지 않는 모델 구조입니다: {arch}")
        if arch in CHANNEL_ARCHES:
            chans = [str(c).strip() for c in (channels or []) if str(c).strip()]
            if not chans or len(set(chans)) != len(chans):
                raise ValueError("이 모델 구조는 channels(예: [\"X\",\"Y\",\"Z\"], [\"ULTRASONIC\"])가 필요합니다")
            signals: list[Any] = [_to_vib_sample(item, len(chans)) for item in features_list]
        else:
            chans = []
            signals = [_to_signal_text(item) for item in features_list]
        merged_params = dict(params) if isinstance(params, dict) else {}

        with self._train_lock:
            if self._active_train is not None:
                raise OverflowError(f"이미 다른 학습이 진행 중입니다 (modelId={self._active_train['model_id']})")
            cancel_ev = threading.Event()
            job = {
                "model_id": int(model_id),
                "file_key": key,
                "signals": signals,
                "params": merged_params,
                "arch": arch,
                "channels": chans,
                "started_monotonic": time.monotonic(),
                "cancel_event": cancel_ev,
            }
            self._active_train = job
            self._results.pop(int(model_id), None)

        t = threading.Thread(target=self._run_train_job, args=(job,), name=f"ai-train-{model_id}", daemon=True)
        t.start()
        return {"ok": True, "accepted": True, "modelId": int(model_id), "fileKey": key}

    def _record_result(self, model_id: int, result: dict[str, Any]) -> None:
        with self._train_lock:
            if len(self._results) >= MAX_RESULT_HISTORY:
                oldest = next(iter(self._results))
                self._results.pop(oldest, None)
            self._results[int(model_id)] = result

    def _run_train_job(self, job: dict[str, Any]) -> None:
        """백그라운드 학습 스레드: `pool_train` 실행 후 결과를 인메모리 `_results`에 기록한다."""
        model_id = job["model_id"]
        file_key = job["file_key"]
        params = job["params"]
        signals = job["signals"]
        started = job["started_monotonic"]
        cancel_ev: threading.Event = job["cancel_event"]
        try:
            if cancel_ev.is_set():
                self._cleanup_canceled(model_id, file_key, round(time.monotonic() - started, 2))
                return

            payload = {
                "location": file_key,
                "arch": job.get("arch", ARCH_ULTRA),
                "channels": job.get("channels") or [],
                "sensorData": signals,
                "saveUrl": str(self.storage.local_dir()),
                "nFilters": params.get("filters", params.get("nFilters", 20)),
                "nSupport": params.get("support", params.get("nSupport", 5)),
                "nQuery": params.get("query", params.get("nQuery", 8)),
                "lr": params.get("lr", 5.0e-05),
                "epochs": params.get("epochs", 20),
                "batchSize": params.get("batchSize", 4),
            }
            res = self.pool_train.process(payload)
            elapsed = round(time.monotonic() - started, 2)

            if cancel_ev.is_set() or res.get("cancelled"):
                self._cleanup_canceled(model_id, file_key, elapsed)
                return

            if not res.get("ok"):
                try:
                    self.storage.delete_model_files(file_key)
                except Exception:
                    pass
                self._record_result(model_id, {
                    "ok": True,
                    "modelId": model_id,
                    "fileKey": file_key,
                    "status": "failed",
                    "error": str(res.get("error") or "학습 실패"),
                    "trainSeconds": elapsed,
                })
                return

            self._record_result(model_id, {
                "ok": True,
                "modelId": model_id,
                "fileKey": file_key,
                "status": "ready",
                "sampleCount": len(signals),
                "scoreMin": float(res["min"]),
                "scoreMax": float(res["max"]),
                "scoreMean": float(res["mean"]),
                "threshold": float(res["threshold"]),
                "trainScores": list(res.get("scores") or []),
                "trainSeconds": elapsed,
                "error": "",
                "arch": res.get("arch", job.get("arch", ARCH_ULTRA)),
                "featureMeta": {
                    k: res[k] for k in ("channels", "channelThresholds", "trainCount", "valCount") if k in res
                },
            })
            logger.info(
                "AI model training completed: modelId=%s file_key=%s threshold=%.6g (%.1fs)",
                model_id, file_key, res["threshold"], elapsed,
            )
        except Exception as exc:
            elapsed = round(time.monotonic() - started, 2)
            logger.exception("AI model training failed: modelId=%s", model_id)
            try:
                self.storage.delete_model_files(file_key)
            except Exception:
                pass
            if cancel_ev.is_set():
                self._cleanup_canceled(model_id, file_key, elapsed)
            else:
                self._record_result(model_id, {
                    "ok": True,
                    "modelId": model_id,
                    "fileKey": file_key,
                    "status": "failed",
                    "error": str(exc),
                    "trainSeconds": elapsed,
                })
        finally:
            with self._train_lock:
                if self._active_train is job:
                    self._active_train = None

    def _cleanup_canceled(self, model_id: int, file_key: str, elapsed: float) -> None:
        try:
            self.storage.delete_model_files(file_key)
        except Exception:
            pass
        self._record_result(model_id, {
            "ok": True,
            "modelId": model_id,
            "fileKey": file_key,
            "status": "canceled",
            "trainSeconds": elapsed,
            "error": "",
        })

    def get_train_status(self, model_id: int) -> dict[str, Any]:
        """지정 모델의 현재 학습 상태(`training`/`ready`/`failed`/`canceled`/`unknown`)와 완료 결과를 반환한다."""
        mid = int(model_id)
        with self._train_lock:
            if self._active_train is not None and self._active_train["model_id"] == mid:
                job = self._active_train
                return {
                    "ok": True,
                    "modelId": mid,
                    "fileKey": job["file_key"],
                    "status": "training",
                    "running": True,
                    "elapsedSeconds": round(time.monotonic() - job["started_monotonic"], 1),
                }
            res = self._results.get(mid)
            if res is not None:
                return dict(res)
        return {"ok": True, "modelId": mid, "status": "unknown", "running": False}

    def cancel_train(self, model_id: int, file_key: str | None = None) -> dict[str, Any]:
        """진행 중 학습 워커를 즉시 종료하고 임시/모델 파일을 삭제한다."""
        target_id = int(model_id)
        active_key = ""
        cancelled_worker = False
        with self._train_lock:
            job = self._active_train
            if job is not None and job["model_id"] == target_id:
                job["cancel_event"].set()
                active_key = job["file_key"]

        cleanup_key = active_key or (str(file_key).strip() if file_key else "")
        if active_key and self.pool_train is not None:
            cancelled_worker = bool(self.pool_train.cancel(active_key))
        if cleanup_key and cleanup_key != DEFAULT_MODEL_KEY:
            try:
                self.storage.delete_model_files(cleanup_key)
            except Exception:
                pass
        self._record_result(target_id, {
            "ok": True,
            "modelId": target_id,
            "fileKey": cleanup_key,
            "status": "canceled",
            "error": "",
        })
        return {"ok": True, "modelId": target_id, "cancelled": cancelled_worker or bool(cleanup_key)}

    def delete_model_files(self, file_key: str) -> dict[str, Any]:
        """스토리지에서 지정 `file_key`의 모델 파일을 삭제한다(`default` 삭제 금지)."""
        removed = self.storage.delete_model_files(file_key)
        return {"ok": True, "fileKey": file_key, "removed": removed}

    def cleanup_orphans(self, valid_file_keys: list[str]) -> dict[str, Any]:
        """Spring이 전달한 DB 유효 `file_key` 목록에 없는 고아·임시 모델 파일을 정리한다."""
        valid = set(str(k) for k in (valid_file_keys or []))
        with self._train_lock:
            if self._active_train is not None:
                valid.add(self._active_train["file_key"])
        removed = self.storage.cleanup_orphans(valid)
        return {"ok": True, "removed": removed}
