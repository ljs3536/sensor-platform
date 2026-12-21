package com.sensorplatform.system.job;

import com.sensorplatform.common.job.JobLock;
import com.sensorplatform.common.job.WorkerHeartbeat;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 원본 {@code packet} 보관 기한 초과분 일일 삭제({@code RetentionScheduler}, Phase B). Python {@code RetentionWorker}를 옮겼다.
 * <ul>
 *   <li>60초마다 {@link #tick()}이 불리고, KST {@code runHour}시에 하루 1회만 {@link #runOnce()}를 실행한다.</li>
 *   <li>보관 일수는 {@code app_setting.retention_days.days}(기본 180, 0이면 삭제 안 함).</li>
 *   <li>AI 학습에 쓰인 패킷({@code ai_model_packet})은 지우지 않는다. 한 번에 {@code batchSize}건씩, 50ms 쉬며 반복.</li>
 * </ul>
 * 실행은 MariaDB 이름 잠금({@value #LOCK_NAME}) 안에서만 한다.
 */
public class RetentionJob {

    private static final Logger log = LoggerFactory.getLogger(RetentionJob.class);
    public static final String LOCK_NAME = "job_retention";
    static final int DEFAULT_DAYS = 180;
    static final long PAUSE_MS = 50;

    /** DB 접근. 운영은 {@link JdbcRetentionStore}. */
    public interface Store {
        /** {@code app_setting.retention_days} 원본 값({@code {"days": n}} 맵 등, 없으면 null). */
        Object retentionSetting();

        /** 만료 패킷을 최대 {@code limit}건 지우고 지운 건수를 돌려준다. */
        int deleteExpiredBatch(int days, int limit);
    }

    /** 1회 실행 결과(Python {@code run_once} 반환값과 같은 필드). */
    public record Result(int days, long deleted, int batches, boolean skipped) {}

    private final Store store;
    private final WorkerHeartbeat heartbeat;
    private final JobLock lock;
    private final Clock clock;
    private final int runHour;
    private final int batchSize;
    private final BooleanSupplier stopRequested;
    private final Sleeper sleeper;
    private String lastRunDate = "";

    /** 배치 사이 휴지(테스트에서 바꿔 끼운다). */
    @FunctionalInterface
    public interface Sleeper {
        void sleep(long millis) throws InterruptedException;
    }

    public RetentionJob(Store store, WorkerHeartbeat heartbeat, JobLock lock, Clock clock, int runHour, int batchSize,
                        BooleanSupplier stopRequested, Sleeper sleeper) {
        this.store = store;
        this.heartbeat = heartbeat;
        this.lock = lock;
        this.clock = clock;
        this.runHour = runHour;
        this.batchSize = batchSize;
        this.stopRequested = stopRequested;
        this.sleeper = sleeper;
    }

    public void starting() {
        heartbeat.beat("starting", null, true);
    }

    /** {@code app_setting.retention_days.days}. 없거나 잘못되면 180, 음수는 0. */
    int retentionDays() {
        Object val = store.retentionSetting();
        if (val instanceof Map<?, ?> m && m.containsKey("days")) {
            Object d = m.get("days");
            try {
                long days = d instanceof Number n ? n.longValue() : Long.parseLong(String.valueOf(d).trim());
                return (int) Math.max(0, Math.min(Integer.MAX_VALUE, days));
            } catch (NumberFormatException ex) {
                return DEFAULT_DAYS;
            }
        }
        return DEFAULT_DAYS;
    }

    /** 만료 패킷이 남지 않을 때까지 배치 삭제를 반복한다. */
    public Result runOnce() {
        int days = retentionDays();
        if (days <= 0) return new Result(days, 0, 0, true);
        long total = 0;
        int batches = 0;
        while (!stopRequested.getAsBoolean()) {
            int deleted = store.deleteExpiredBatch(days, batchSize);
            total += deleted;
            batches++;
            if (deleted < batchSize) break;
            try {
                sleeper.sleep(PAUSE_MS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        if (total > 0) log.info("Retention batch deleted {} packets (days={}, batches={})", total, days, batches);
        return new Result(days, total, batches, false);
    }

    /** 60초 주기 호출: 실행 시각이면 하루 1회 실행, 아니면 idle 신호(5분 간격으로 줄여 씀). */
    public void tick() {
        try {
            LocalDateTime now = LocalDateTime.now(clock);
            String today = LocalDate.from(now).toString();
            if (now.getHour() == runHour && !today.equals(lastRunDate)) {
                Optional<Result> res = lock.run(LOCK_NAME, this::runOnce);
                // 잠금을 못 잡았으면 다른 프로세스가 오늘 몫을 돌리는 중이다. 어느 쪽이든 오늘은 끝난 것으로 본다.
                lastRunDate = today;
                if (res.isPresent()) {
                    Map<String, Object> detail = new LinkedHashMap<>();
                    detail.put("lastRun", today);
                    detail.put("deleted", res.get().deleted());
                    if (res.get().skipped()) detail.put("disabled", true);
                    heartbeat.beat("ok", detail, true);
                }
            } else {
                Map<String, Object> detail = new LinkedHashMap<>();
                detail.put("lastRun", lastRunDate);
                heartbeat.beat("idle", detail, false);
            }
        } catch (RuntimeException ex) {
            log.warn("RetentionJob error: {}", ex.toString());
            Map<String, Object> detail = new LinkedHashMap<>();
            String msg = String.valueOf(ex.getMessage());
            detail.put("error", msg.length() > 200 ? msg.substring(0, 200) : msg);
            heartbeat.beat("error", detail, true);
        }
    }

    String lastRunDate() {
        return lastRunDate;
    }
}
