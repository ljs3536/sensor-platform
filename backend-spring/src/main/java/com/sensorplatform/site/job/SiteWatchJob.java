package com.sensorplatform.site.job;

import com.sensorplatform.common.job.JobLock;
import com.sensorplatform.common.job.WorkerHeartbeat;
import com.sensorplatform.site.job.SiteStateEvaluator.SensorState;
import com.sensorplatform.site.job.SiteWatchStore.SiteEvent;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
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

    private final SiteWatchStore store;
    private final BooleanSupplier receiverConnected;
    private final List<AlertNotifier> notifiers;
    private final WorkerHeartbeat heartbeat;
    private final JobLock lock;
    private final Clock clock;
    private final int historyKeepDays;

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

    /** 결과 상태와 상세. */
    public record CycleResult(String status, Map<String, Object> detail) {}

    /** 점검 1회 + 생존 신호. 예외를 밖으로 던지지 않는다(스케줄이 멈추지 않도록). */
    public CycleResult runCycle() {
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
        for (SiteStateEvaluator.SiteRow row : store.fetchSiteRows()) {
            evaluated.add(SiteStateEvaluator.evaluate(row, true, now));
        }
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
