package com.sensorplatform.model.job;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sensorplatform.common.error.ApiException;
import com.sensorplatform.common.job.JobLock;
import com.sensorplatform.common.job.WorkerHeartbeat;
import com.sensorplatform.dsp.DspError;
import com.sensorplatform.dsp.VibFeatures;
import com.sensorplatform.model.service.VibModelService;
import com.sensorplatform.model.service.VibModelService.InferResult;
import com.sensorplatform.model.service.VibModelService.Sample;
import com.sensorplatform.model.service.VibModelService.VibSettings;
import java.util.HashMap;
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
 * Phase E 진동 자동 추론 스케줄러 (커서 {@code worker_cursor('auto_infer_vib')}).
 * <p>
 * - 대상은 운영자가 그 센서에 모델을 직접 적용한 장치다. 표시 이름이 없어도 추론한다(진동은 공용 기본 모델이 없다).
 * - PIEZO는 패킷마다, ADXL은 X·Y·Z가 모두 모인 세트마다 1회 추론한다. 세트는 <b>마지막으로 들어온 축 패킷</b>에
 *   커서가 닿을 때 처리하므로 같은 세트를 두 번 추론하지 않는다.
 * - 축이 덜 모인 세트는 {@code incompleteGraceS}(기본 120초) 동안 커서를 멈춰 기다리고, 넘으면 버리고 지나간다.
 * - 3축 합성 속도 SRSS가 {@code minSrssMmS} 미만이면 설비 정지(유휴)로 보고 추론하지 않는다(학습과 같은 기준).
 * - 특징은 반드시 그 모델의 {@code preprocess_config} 스냅샷으로 만든다(전역 통계 설정이 바뀌어도 학습과 동일).
 * - 입력·모델 불일치(400)·모델 파일 없음(404)·디코드 오류는 건너뛰고, AI 서버·DB 일시 장애는 커서를 멈춰 재시도한다.
 */
public class VibAutoInferJob {

    private static final Logger log = LoggerFactory.getLogger(VibAutoInferJob.class);

    public static final String CURSOR_KEY = "auto_infer_vib";
    public static final String LOCK_NAME = "job_auto_infer_vib";

    @FunctionalInterface
    public interface InferClient {
        InferResult infer(String fileKey, List<List<Double>> features);
    }

    private final VibAutoInferStore store;
    private final InferClient client;
    private final WorkerHeartbeat heartbeat;
    private final JobLock lock;
    private final ObjectMapper mapper;
    private final int stableWindowS;
    private final int batchSize;
    private final double rateLimitHz;
    private final BooleanSupplier stopping;
    private final AutoInferJob.Sleeper sleeper;
    private final Runnable onInferred;
    private final AtomicLong totalInferred = new AtomicLong();
    private final AtomicLong totalSkipped = new AtomicLong();
    private final AtomicLong totalIdle = new AtomicLong();
    /** 센서별 연속 이상 횟수(직전 결과 기준). 현장 AI 상태(good·watch·over)가 바뀔 수 있을 때만 재판정을 요청한다. */
    private final Map<String, Integer> anomalyStreak = new java.util.concurrent.ConcurrentHashMap<>();
    private long lastInferMs = 0L;

    public VibAutoInferJob(VibAutoInferStore store, InferClient client, WorkerHeartbeat heartbeat, JobLock lock, ObjectMapper mapper,
                           int stableWindowS, int batchSize, double rateLimitHz, BooleanSupplier stopping,
                           AutoInferJob.Sleeper sleeper) {
        this(store, client, heartbeat, lock, mapper, stableWindowS, batchSize, rateLimitHz, stopping, sleeper, () -> {});
    }

    public VibAutoInferJob(VibAutoInferStore store, InferClient client, WorkerHeartbeat heartbeat, JobLock lock, ObjectMapper mapper,
                           int stableWindowS, int batchSize, double rateLimitHz, BooleanSupplier stopping,
                           AutoInferJob.Sleeper sleeper, Runnable onInferred) {
        this.store = store;
        this.client = client;
        this.heartbeat = heartbeat;
        this.lock = lock;
        this.mapper = mapper;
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

    public void runCycle() {
        if (stopping.getAsBoolean()) return;
        try {
            Optional<Map<String, Object>> ran = lock.run(LOCK_NAME, () -> {
                Map<String, Object> last = Map.of("fetched", 0);
                for (int round = 0; round < 10 && !stopping.getAsBoolean(); round++) {
                    last = runOnce();
                    int fetched = ((Number) last.getOrDefault("fetched", 0)).intValue();
                    if (fetched < batchSize || Boolean.TRUE.equals(last.get("halted")) || Boolean.TRUE.equals(last.get("waiting"))) break;
                }
                return last;
            });
            if (ran.isPresent()) {
                heartbeat.beat("ok", Map.of("inferred", totalInferred.get(), "skipped", totalSkipped.get(),
                    "idle", totalIdle.get()), false);
            }
        } catch (Exception ex) {
            log.warn("VibAutoInferJob cycle error: {}", ex.toString());
            heartbeat.beat("error", Map.of("error", String.valueOf(ex.getMessage())), true);
        }
    }

    /** 1배치 처리. 결과: fetched, inferred, skipped, idle, cursor, halted(일시 장애), waiting(미완성 세트 대기). */
    public Map<String, Object> runOnce() {
        long cursorId = store.getCursor(CURSOR_KEY);
        List<Map<String, Object>> rows = store.fetchStableVibPacketsAfter(cursorId, stableWindowS, batchSize);
        Map<String, Object> out = new LinkedHashMap<>();
        if (rows.isEmpty()) {
            out.put("fetched", 0);
            out.put("cursor", cursorId);
            out.put("halted", false);
            out.put("waiting", false);
            return out;
        }
        VibSettings settings = VibSettings.of(store.vibSettings());
        Map<String, Optional<VibAutoInferStore.Target>> targets = new HashMap<>();
        Map<Long, Map<String, Object>> configs = new HashMap<>();
        int inferred = 0;
        boolean siteChanged = false;
        int skipped = 0;
        int idle = 0;
        long lastId = cursorId;
        boolean halted = false;
        boolean waiting = false;

        for (Map<String, Object> row : rows) {
            if (stopping.getAsBoolean()) break;
            long pid = ((Number) row.get("id")).longValue();
            String type = String.valueOf(row.getOrDefault("sensor_type", "")).toUpperCase(Locale.ROOT);
            String mac = String.valueOf(row.getOrDefault("mac", "")).trim().toUpperCase(Locale.ROOT);
            if (!settings.enabled()) {
                lastId = pid;
                skipped++;
                continue;
            }
            VibAutoInferStore.Target t = targets.computeIfAbsent(mac + "|" + type,
                k -> Optional.ofNullable(store.findTarget(mac, type))).orElse(null);
            if (t == null || !t.autoInferEnabled() || !"ready".equals(t.status())) {
                lastId = pid;
                skipped++;
                continue;
            }

            Sample sample;
            if ("ADXL".equals(type)) {
                String setKey = String.valueOf(row.getOrDefault("set_key", ""));
                if (setKey.isEmpty()) {
                    lastId = pid;
                    skipped++;
                    continue;
                }
                List<Sample> sets = VibModelService.groupAdxl(store.loadSetPackets(mac, setKey));
                if (sets.isEmpty()) {
                    double age = row.get("age_s") instanceof Number n ? n.doubleValue() : 0.0;
                    if (age >= settings.incompleteGraceS()) {
                        log.debug("Dropping incomplete ADXL set {} (mac={}, age {}s)", setKey, mac, age);
                        lastId = pid;
                        skipped++;
                        continue;
                    }
                    waiting = true; // 나머지 축을 기다린다(커서를 이 패킷 앞에 둔다)
                    break;
                }
                sample = sets.get(0);
                if (pid != sample.representativeId()) {
                    lastId = pid; // 세트의 마지막 축에서 한 번만 추론
                    continue;
                }
            } else if ("PIEZO".equals(type)) {
                Map<String, Object> full = store.loadPacket(pid);
                if (full == null) {
                    lastId = pid;
                    skipped++;
                    continue;
                }
                sample = VibModelService.piezoSample(full);
            } else {
                lastId = pid;
                skipped++;
                continue;
            }

            Map<String, Object> cfg;
            List<List<Double>> features;
            try {
                cfg = configs.computeIfAbsent(t.modelId(), id -> parseConfig(t.preprocessConfig()));
                if (settings.minSrssMmS() > 0 && VibFeatures.srssMms(sample.measurement(), cfg) < settings.minSrssMmS()) {
                    lastId = pid;
                    idle++;
                    continue;
                }
                features = VibFeatures.features(sample.measurement(), cfg);
            } catch (DspError | IllegalArgumentException ex) {
                log.warn("Skipping vibration sample packet id={} (model {}): {}", pid, t.modelId(), ex.getMessage());
                lastId = pid;
                skipped++;
                continue;
            }

            waitRateLimit();
            if (stopping.getAsBoolean()) break;
            try {
                InferResult res = client.infer(t.fileKey(), features);
                boolean anomaly = t.threshold() != null && res.score() >= t.threshold();
                store.recordAutoInfer(sample.representativeId(), sample.setKey(), t, res.score(), anomaly,
                    res.detail() == null ? null : mapper.writeValueAsString(res.detail()));
                inferred++;
                int prevStreak = anomalyStreak.getOrDefault(mac, -1);
                int nextStreak = anomaly ? Math.max(prevStreak, 0) + 1 : 0;
                anomalyStreak.put(mac, nextStreak);
                // 처음 본 센서, 정상↔이상 전환, 연속 횟수가 알람 기준에 닿기 전까지만 요청한다.
                if (prevStreak < 0 || (prevStreak == 0) != (nextStreak == 0)
                        || (anomaly && nextStreak <= settings.alarmStreak())) {
                    siteChanged = true;
                }
                lastId = pid;
            } catch (ApiException ex) {
                if (ex.getStatus() == HttpStatus.NOT_FOUND || ex.getStatus() == HttpStatus.BAD_REQUEST) {
                    log.warn("Vibration infer rejected for model {} packet id={} ({}): {}", t.modelId(), pid, ex.getStatus(), ex.getMessage());
                    skipped++;
                    lastId = pid;
                } else {
                    log.error("Vibration auto-infer transient failure at packet id={} (will retry): {}", pid, ex.getMessage());
                    halted = true;
                    break;
                }
            } catch (Exception ex) {
                log.error("Vibration auto-infer transient failure at packet id={} (will retry): {}", pid, ex.toString());
                halted = true;
                break;
            }
        }

        if (lastId > cursorId) store.setCursor(CURSOR_KEY, lastId);
        totalInferred.addAndGet(inferred);
        totalSkipped.addAndGet(skipped);
        totalIdle.addAndGet(idle);
        if (siteChanged) {
            onInferred.run();
        }
        out.put("fetched", rows.size());
        out.put("inferred", inferred);
        out.put("skipped", skipped);
        out.put("idle", idle);
        out.put("cursor", lastId);
        out.put("halted", halted);
        out.put("waiting", waiting);
        return out;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> parseConfig(String json) {
        try {
            Map<String, Object> m = json == null ? null : mapper.readValue(json, Map.class);
            if (m == null || m.isEmpty()) throw new IllegalArgumentException("모델에 진동 전처리 설정이 없습니다");
            return m;
        } catch (IllegalArgumentException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalArgumentException("진동 전처리 설정을 읽을 수 없습니다: " + ex.getMessage());
        }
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
