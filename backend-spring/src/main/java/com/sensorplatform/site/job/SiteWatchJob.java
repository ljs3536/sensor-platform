package com.sensorplatform.site.job;

import com.sensorplatform.common.job.JobLock;
import com.sensorplatform.common.job.WorkerHeartbeat;
import com.sensorplatform.site.job.SiteStateEvaluator.SensorState;
import com.sensorplatform.site.job.SiteWatchStore.SiteEvent;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BooleanSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 현장 상태 감시 작업({@code SiteWatchScheduler}, Phase B). Python {@code SiteWatchWorker}를 옮겼다.
 * <ol>
 *   <li>수신기(ingestor MQTT)가 끊겼으면 점검을 보류한다. 끊긴 동안 모든 센서가 {@code lost}로 바뀌는 오탐 폭주를 막는다.</li>
 *   <li>센서 전체를 {@link SiteStateEvaluator}로 판정해 {@code site_state}/{@code site_state_history}에 기록한다.</li>
 *   <li>{@code alarm}·{@code lost}·{@code ai_warn}(진동 AI 연속 이상)으로의 전이만 {@link AlertNotifier}로 통지한다.</li>
 *   <li>결과와 무관하게 매 주기 {@code worker_heartbeat('site_watch')}를 남긴다(3.2 감시 중단 판정).</li>
 * </ol>
 * 1회 실행은 MariaDB 이름 잠금({@value #LOCK_NAME}) 안에서만 돈다. 같은 작업이 다른 프로세스에서 돌고 있으면 건너뛴다.
 */
public class SiteWatchJob {

    private static final Logger log = LoggerFactory.getLogger(SiteWatchJob.class);
    /** Python {@code site_watch_worker.LOCK_NAME}과 같은 이름. */
    public static final String LOCK_NAME = "job_site_watch";
    /** 짧은 시간에 몰린 재판정 요청을 합치는 최소 간격(ms). */
    public static final long RECHECK_MIN_GAP_MS = 2_000L;

    /** 감시 전용 스케줄러에 지연 실행을 위임하는 콜백(테스트에서 직접 교체 가능). */
    @FunctionalInterface
    public interface RecheckScheduler {
        void schedule(Runnable task, long delayMs);
    }

    private final SiteWatchStore store;
    private final BooleanSupplier receiverConnected;
    private final List<AlertNotifier> notifiers;
    private final WorkerHeartbeat heartbeat;
    private final JobLock lock;
    private final Clock clock;
    private final int historyKeepDays;

    /** 마지막 점검에서 연결이 정상이 아니었던({@code link != "ok"}) MAC 집합. */
    private volatile Set<String> abnormalLinkMacs = Set.of();
    private volatile RecheckScheduler recheckScheduler;
    private final Object recheckLock = new Object();
    private boolean running;
    private boolean scheduled;
    private boolean pendingWhileRunning;
    private long lastFinishMs;
    private long scheduledDueMs;

    public SiteWatchJob(SiteWatchStore store, BooleanSupplier receiverConnected, List<AlertNotifier> notifiers,
                        WorkerHeartbeat heartbeat, JobLock lock, Clock clock, int historyKeepDays) {
        this.store = store;
        this.receiverConnected = receiverConnected;
        this.notifiers = List.copyOf(notifiers);
        this.heartbeat = heartbeat;
        this.lock = lock;
        this.clock = clock;
        this.historyKeepDays = historyKeepDays;
    }

    /** 기동 직후 1회: 감시가 시작됐음을 알린다. */
    public void starting() {
        heartbeat.beat("starting", null, true);
    }

    /** 감시 스케줄러가 켜져 있을 때만 즉시 재판정 스케줄러를 연결한다. */
    public void enableRecheck(RecheckScheduler scheduler) {
        this.recheckScheduler = scheduler;
    }

    /** 종료 시 더 이상 지연 재판정을 예약하지 않도록 해제한다. */
    public void disableRecheck() {
        this.recheckScheduler = null;
        synchronized (recheckLock) {
            pendingWhileRunning = false;
            scheduled = false;
        }
    }

    /** 마지막 점검에서 해당 센서의 연결이 비정상({@code lost}·{@code none}·{@code stopped}·{@code offline})이었는지 반환한다. */
    public boolean isLinkAbnormal(String mac) {
        return mac != null && abnormalLinkMacs.contains(mac);
    }

    /**
     * 변경 이벤트에 따른 즉시 재판정을 요청한다.
     * <ul>
     *   <li>{@code SITE_WATCH_ENABLED=false} 등으로 스케줄러가 연결되지 않았으면 무시한다.</li>
     *   <li>직전 점검 완료 후 {@value #RECHECK_MIN_GAP_MS}ms 이내 요청은 남은 시간 뒤 1회로 합친다.</li>
     *   <li>이미 점검 중이면 끝난 뒤 1회 더 실행한다.</li>
     * </ul>
     */
    public void requestRecheck() {
        requestRecheck(0L);
    }

    /**
     * {@link #requestRecheck()}와 같되, 최소 {@code minDelayMs} 뒤에 판정한다.
     * 실시간 패킷처럼 DB 저장보다 먼저 오는 이벤트용. 이미 더 이른 판정이 예약돼 있으면
     * 그 판정이 끝난 뒤 한 번 더 실행해 늦게 저장된 데이터를 놓치지 않는다.
     */
    public void requestRecheck(long minDelayMs) {
        RecheckScheduler scheduler = this.recheckScheduler;
        if (scheduler == null) return;
        long minDelay = Math.max(0L, minDelayMs);
        long delayMs;
        synchronized (recheckLock) {
            if (running) {
                pendingWhileRunning = true;
                return;
            }
            long nowMs = clock.millis();
            if (scheduled) {
                if (nowMs + minDelay > scheduledDueMs) pendingWhileRunning = true;
                return;
            }
            long elapsed = lastFinishMs == 0L ? RECHECK_MIN_GAP_MS : Math.max(0L, nowMs - lastFinishMs);
            delayMs = Math.max(minDelay, elapsed >= RECHECK_MIN_GAP_MS ? 0L : (RECHECK_MIN_GAP_MS - elapsed));
            scheduled = true;
            scheduledDueMs = nowMs + delayMs;
        }
        try {
            scheduler.schedule(this::runScheduledRecheck, delayMs);
        } catch (RuntimeException ex) {
            synchronized (recheckLock) {
                scheduled = false;
            }
            log.warn("SiteWatchJob recheck schedule failed: {}", ex.toString());
        }
    }

    private void runScheduledRecheck() {
        synchronized (recheckLock) {
            scheduled = false;
        }
        runCycle();
    }

    /** 결과 상태와 상세. */
    public record CycleResult(String status, Map<String, Object> detail) {}

    /** 점검 1회 + 생존 신호. 예외를 밖으로 던지지 않는다(스케줄이 멈추지 않도록). */
    public CycleResult runCycle() {
        synchronized (recheckLock) {
            running = true;
        }
        String status = "ok";
        Map<String, Object> detail = new LinkedHashMap<>();
        try {
            if (!receiverConnected.getAsBoolean()) {
                status = "receiver_down";
            } else {
                Optional<List<SiteEvent>> events = lock.run(LOCK_NAME, this::checkOnce);
                if (events.isPresent()) {
                    detail.put("events", events.get().size());
                } else {
                    // 다른 프로세스가 이번 점검을 하고 있다. 그쪽이 같은 행에 신호를 남기므로 여기서는 기록만 구분.
                    status = "skipped";
                    detail.put("reason", "locked");
                }
            }
        } catch (RuntimeException ex) {
            log.warn("SiteWatchJob error: {}", ex.toString());
            status = "error";
            String msg = String.valueOf(ex.getMessage());
            detail.put("error", msg.length() > 200 ? msg.substring(0, 200) : msg);
        } finally {
            boolean triggerAgain = false;
            RecheckScheduler scheduler = this.recheckScheduler;
            synchronized (recheckLock) {
                running = false;
                lastFinishMs = clock.millis();
                if (pendingWhileRunning) {
                    pendingWhileRunning = false;
                    if (!scheduled && scheduler != null) {
                        scheduled = true;
                        triggerAgain = true;
                    }
                }
            }
            if (triggerAgain) {
                try {
                    scheduler.schedule(this::runScheduledRecheck, RECHECK_MIN_GAP_MS);
                } catch (RuntimeException ex) {
                    synchronized (recheckLock) {
                        scheduled = false;
                    }
                    log.warn("SiteWatchJob follow-up recheck schedule failed: {}", ex.toString());
                }
            }
        }
        if (!"skipped".equals(status)) heartbeat.beat(status, detail, true);
        return new CycleResult(status, detail);
    }

    /** 통지 대상: 위험·AI 이상·미수신. 사용자가 정지했거나 수신 이력이 없는 센서의 미수신은 통지하지 않는다. */
    private static boolean needsNotice(SiteEvent ev) {
        return switch (ev.state()) {
            case "alarm", "ai_warn" -> true;
            case "lost" -> "lost".equals(ev.link());
            default -> false;
        };
    }

    /** 수신기 연결 상태에서 센서 전체를 1회 점검하고 전이 이벤트를 돌려준다. */
    List<SiteEvent> checkOnce() {
        LocalDateTime now = LocalDateTime.now(clock);
        List<SensorState> evaluated = new ArrayList<>();
        Set<String> abnormal = new LinkedHashSet<>();
        for (SiteStateEvaluator.SiteRow row : store.fetchSiteRows()) {
            SensorState st = SiteStateEvaluator.evaluate(row, true, now);
            evaluated.add(st);
            if (!"ok".equals(st.link())) {
                abnormal.add(st.mac());
            }
        }
        this.abnormalLinkMacs = Set.copyOf(abnormal);
        List<SiteEvent> events = store.recordSiteStates(evaluated, now, historyKeepDays);
        for (SiteEvent ev : events) {
            if (!needsNotice(ev)) continue;
            for (AlertNotifier n : notifiers) {
                try {
                    n.notify(ev);
                } catch (RuntimeException ex) {
                    log.warn("AlertNotifier error: {}", ex.toString());
                }
            }
        }
        return events;
    }
}
