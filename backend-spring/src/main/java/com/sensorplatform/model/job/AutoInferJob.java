package com.sensorplatform.model.job;

import com.sensorplatform.common.error.ApiException;
import com.sensorplatform.common.job.JobLock;
import com.sensorplatform.common.job.WorkerHeartbeat;
import com.sensorplatform.dsp.DspError;
import com.sensorplatform.model.service.ModelService;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;

/**
 * Phase D3 초음파 자동 추론 스케줄러(Python {@code auto_infer_worker.py} 이식).
 * <p>
 * - {@code worker_cursor('auto_infer')} + {@code inserted_at} 3초 안정구간 조건으로 패킷을 순차 조회한다.
 * - Java {@link ModelService#decodeUltraFeatures}로 320빈 특징 배열을 산출해 DB 미접근 {@code sensor-ai}에
 *   전달하고, 반환된 점수로 {@code ai_infer} 및 {@code device.last_auto_infer_id}를 기록한다.
 * - 영구 디코드 불가({@link DspError})는 경고 후 커서를 전진하고, AI/DB 일시 장애 시에는 커서를 멈춰 재시도한다.
 */
public class AutoInferJob {

    private static final Logger log = LoggerFactory.getLogger(AutoInferJob.class);

    public static final String CURSOR_KEY = "auto_infer";
    public static final String LOCK_NAME = "job_auto_infer";

    @FunctionalInterface
    public interface InferClient {
        double infer(String fileKey, List<Double> features);
    }

    @FunctionalInterface
    public interface Sleeper {
        void sleep(long millis) throws InterruptedException;
    }

    private final AutoInferStore store;
    private final InferClient client;
    private final WorkerHeartbeat heartbeat;
    private final JobLock lock;
    private final int stableWindowS;
    private final int batchSize;
    private final double rateLimitHz;
    private final BooleanSupplier stopping;
    private final Sleeper sleeper;
    private final Runnable onInferred;
    private final AtomicLong totalInferred = new AtomicLong();
    private final AtomicLong totalSkipped = new AtomicLong();
    /** 센서별 직전 자동 추론 이상 여부. 바뀔 때만 현장 상태 재판정을 요청한다(매 추론마다 요청하지 않음). */
    private final Map<String, Boolean> lastAnomaly = new java.util.concurrent.ConcurrentHashMap<>();
    private long lastInferMs = 0L;

    public AutoInferJob(AutoInferStore store, InferClient client, WorkerHeartbeat heartbeat, JobLock lock,
                        int stableWindowS, int batchSize, double rateLimitHz,
                        BooleanSupplier stopping, Sleeper sleeper) {
        this(store, client, heartbeat, lock, stableWindowS, batchSize, rateLimitHz, stopping, sleeper, () -> {});
    }

    public AutoInferJob(AutoInferStore store, InferClient client, WorkerHeartbeat heartbeat, JobLock lock,
                        int stableWindowS, int batchSize, double rateLimitHz,
                        BooleanSupplier stopping, Sleeper sleeper, Runnable onInferred) {
        this.store = store;
        this.client = client;
        this.heartbeat = heartbeat;
        this.lock = lock;
        this.stableWindowS = Math.max(0, stableWindowS);
        this.batchSize = Math.max(1, batchSize);
        this.rateLimitHz = Math.max(0.1, rateLimitHz);
        this.stopping = stopping;
        this.sleeper = sleeper;
        this.onInferred = onInferred == null ? () -> {} : onInferred;
    }

    public void starting() {
        heartbeat.beat("starting", null, true);
    }

    /** 주기 실행 진입점: DB 이름 잠금 안에서 배치를 따라잡고 생존 신호를 갱신한다. */
    public void runCycle() {
        if (stopping.getAsBoolean()) return;
        try {
            Optional<Map<String, Object>> ran = lock.run(LOCK_NAME, () -> {
                Map<String, Object> last = Map.of("fetched", 0);
                // 밀린 배치가 가득 차면 최대 10회 연속 따라잡기(속도 제한 내부 적용)
                for (int round = 0; round < 10 && !stopping.getAsBoolean(); round++) {
                    last = runOnce();
                    int fetched = ((Number) last.getOrDefault("fetched", 0)).intValue();
                    boolean halted = Boolean.TRUE.equals(last.get("halted"));
                    if (fetched < batchSize || halted) break;
                }
                return last;
            });
            if (ran.isPresent()) {
                heartbeat.beat("ok", Map.of(
                    "inferred", totalInferred.get(),
                    "skipped", totalSkipped.get()
                ), false);
            }
        } catch (Exception ex) {
            log.warn("AutoInferJob cycle error: {}", ex.toString());
            heartbeat.beat("error", Map.of("error", String.valueOf(ex.getMessage())), true);
        }
    }

    /** 안정구간을 통과한 1배치(최대 {@code batchSize}건)를 처리하고 커서를 전진시킨다. */
    public Map<String, Object> runOnce() {
        long cursorId = store.getCursor(CURSOR_KEY);
        List<Map<String, Object>> rows = store.fetchStablePacketsAfter(cursorId, stableWindowS, batchSize);
        if (rows.isEmpty()) {
            return Map.of("fetched", 0, "inferred", 0, "skipped", 0, "cursor", cursorId, "halted", false);
        }

        boolean enabled = store.isGloballyEnabled();
        int inferred = 0;
        boolean siteChanged = false;
        int skipped = 0;
        long lastId = cursorId;
        boolean halted = false;

        for (Map<String, Object> row : rows) {
            if (stopping.getAsBoolean()) break;
            long pid = ((Number) row.get("id")).longValue();
            String stype = String.valueOf(row.getOrDefault("sensor_type", "")).toUpperCase(Locale.ROOT);
            if (!enabled || !"ULTRASONIC".equals(stype)) {
                lastId = pid;
                skipped++;
                continue;
            }
            String mac = String.valueOf(row.getOrDefault("mac", "")).trim().toUpperCase(Locale.ROOT);
            AutoInferStore.DeviceTarget dev = store.findDevice(mac);
            // 이름 없는(미등록) 장치는 공용 기본 모델로 추론하지 않는다. 모델을 직접 적용한 장치는 이름이 없어도 추론한다.
            boolean named = dev != null && dev.displayName() != null && !dev.displayName().isBlank();
            if (dev == null || (!named && dev.activeModelId() == null) || !dev.autoInferEnabled()) {
                lastId = pid;
                skipped++;
                continue;
            }
            AutoInferStore.ModelRef model = dev.activeModelId() == null
                ? store.findDefaultModel()
                : store.findModelById(dev.activeModelId());
            if (model == null || !"ready".equals(model.status())) {
                lastId = pid;
                skipped++;
                continue;
            }

            List<Double> features;
            try {
                features = ModelService.decodeUltraFeatures(row.get("sensor_data_hex"));
            } catch (DspError ex) {
                log.warn("Skipping undecodable ultrasonic packet id={}: {}", pid, ex.getMessage());
                lastId = pid;
                skipped++;
                continue;
            }

            waitRateLimit();
            if (stopping.getAsBoolean()) break;

            try {
                double score = client.infer(model.fileKey(), features);
                boolean anomaly = model.threshold() != null && score >= model.threshold();
                store.recordAutoInfer(pid, model, mac, score, anomaly);
                inferred++;
                Boolean prevAnomaly = lastAnomaly.put(mac, anomaly);
                if (prevAnomaly == null || prevAnomaly != anomaly) siteChanged = true;
                lastId = pid;
            } catch (ApiException ex) {
                if (ex.getStatus() == HttpStatus.NOT_FOUND || ex.getStatus() == HttpStatus.BAD_REQUEST) {
                    // 모델 파일 누락(404)·입력/모델 불일치(400)는 재시도해도 같으므로 영구 건너뜀
                    log.warn("Model rejected input for fileKey={} (mac={}, {}), skipping packet id={}", model.fileKey(), mac,
                        ex.getStatus(), pid);
                    skipped++;
                    lastId = pid;
                } else {
                    log.error("Auto-infer transient failure at packet id={} (will retry): {}", pid, ex.getMessage());
                    halted = true;
                    break;
                }
            } catch (Exception ex) {
                log.error("Auto-infer transient failure at packet id={} (will retry): {}", pid, ex.toString());
                halted = true;
                break;
            }
        }

        if (lastId > cursorId) {
            store.setCursor(CURSOR_KEY, lastId);
        }
        totalInferred.addAndGet(inferred);
        totalSkipped.addAndGet(skipped);
        if (siteChanged) {
            onInferred.run();
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("fetched", rows.size());
        out.put("inferred", inferred);
        out.put("skipped", skipped);
        out.put("cursor", lastId);
        out.put("halted", halted);
        return out;
    }

    private void waitRateLimit() {
        long minGapMs = Math.round(1000.0 / rateLimitHz);
        long now = System.currentTimeMillis();
        long wait = (lastInferMs + minGapMs) - now;
        if (lastInferMs > 0 && wait > 0) {
            try {
                sleeper.sleep(wait);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        }
        lastInferMs = System.currentTimeMillis();
    }
}
