package com.sensorplatform.site.job;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sensorplatform.common.job.JobLock;
import com.sensorplatform.common.job.WorkerHeartbeat;
import com.sensorplatform.site.job.SiteStateEvaluator.SensorState;
import com.sensorplatform.site.job.SiteStateEvaluator.SiteRow;
import com.sensorplatform.site.job.SiteWatchStore.SiteEvent;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

/**
 * {@link SiteWatchJob} 1회 실행 규칙. Python {@code test_phase_a}의 site_watch 신호 시나리오
 * (receiver_down / ok / error)와 전이·통지 규칙을 메모리 구현으로 재현한다.
 */
class SiteWatchJobTest {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 15, 10, 0, 0);
    private static final Clock CLOCK = Clock.fixed(NOW.atZone(ZoneId.of("Asia/Seoul")).toInstant(), ZoneId.of("Asia/Seoul"));

    /** 기록된 신호. */
    static final class Beats implements WorkerHeartbeat.Sink {
        final List<String> statuses = new ArrayList<>();
        final List<String> details = new ArrayList<>();
        boolean fail;

        @Override
        public void write(String name, int intervalS, String status, String detailJson, String host) {
            if (fail) throw new IllegalStateException("db down");
            statuses.add(status);
            details.add(detailJson);
        }
    }

    /** site_state를 메모리에 두는 저장소. 전이 규칙은 운영 구현과 같은 {@link SiteWatchStore.Transition}. */
    static final class MemStore implements SiteWatchStore {
        final Map<String, String> state = new HashMap<>();
        final Map<String, String> link = new HashMap<>();
        final List<SiteEvent> history = new ArrayList<>();
        List<SiteRow> rows = new ArrayList<>();
        RuntimeException failFetch;

        @Override
        public List<SiteRow> fetchSiteRows() {
            if (failFetch != null) throw failFetch;
            return rows;
        }

        @Override
        public List<SiteEvent> recordSiteStates(List<SensorState> states, LocalDateTime now, int keepDays) {
            List<SiteEvent> events = new ArrayList<>();
            for (SensorState s : states) {
                String prev = state.get(s.mac());
                Transition t = Transition.of(prev, link.put(s.mac(), s.link()), s.state(), s.link());
                state.put(s.mac(), s.state());
                if (t == Transition.CHANGED) {
                    SiteEvent e = new SiteEvent(history.size() + 1, s.mac(), s.name(), s.kind(), prev, s.state(),
                            s.link(), s.alarm(), now.toString());
                    history.add(e);
                    events.add(e);
                }
            }
            return events;
        }
    }

    static final class FreeLock implements JobLock {
        boolean held;
        int runs;

        @Override
        public <T> Optional<T> run(String name, Supplier<T> work) {
            if (held) return Optional.empty();
            runs++;
            return Optional.ofNullable(work.get());
        }
    }

    private static SiteRow vib(String mac, String lastAt, double vibe) {
        return new SiteRow(mac, mac, LocalDateTime.parse(lastAt.replace(' ', 'T')), "PIEZO",
                Map.of("SENSING_PERIOD", "60"), 4.5, null, null, vibe, null, null, List.of());
    }

    private final Beats beats = new Beats();
    private final MemStore store = new MemStore();
    private final FreeLock lock = new FreeLock();
    private final List<SiteEvent> notified = new ArrayList<>();
    private boolean receiver = true;

    private SiteWatchJob job() {
        WorkerHeartbeat hb = new WorkerHeartbeat(beats, new ObjectMapper(), "site_watch", 60, 0, () -> 0L);
        return new SiteWatchJob(store, () -> receiver, List.of(notified::add), hb, lock, CLOCK, 180);
    }

    @Test
    void receiverDownSkipsCheckButStillBeats() {
        receiver = false;
        store.rows = List.of(vib("V1", "2026-12-15 09:00:00", 1.0));
        SiteWatchJob.CycleResult r = job().runCycle();
        assertEquals("receiver_down", r.status());
        assertEquals(List.of("receiver_down"), beats.statuses);
        assertTrue(store.state.isEmpty(), "수신 끊김 중에는 상태를 바꾸지 않는다(lost 폭주 방지)");
        assertEquals(0, lock.runs);
    }

    @Test
    void okCycleRecordsStatesAndNotifiesOnlyAlarmOrLost() {
        SiteWatchJob job = job();
        store.rows = List.of(vib("V1", "2026-12-15 09:59:50", 1.0), vib("V2", "2026-12-15 09:59:50", 3.0));
        assertEquals("ok", job.runCycle().status());          // 최초: 기준 행만, 이벤트 없음
        assertEquals(Map.of("V1", "good", "V2", "warn"), store.state);
        assertEquals(List.of(), notified);

        store.rows = List.of(vib("V1", "2026-12-15 09:59:50", 5.0), vib("V2", "2026-12-15 09:59:50", 1.0));
        SiteWatchJob.CycleResult r = job.runCycle();
        assertEquals(Map.of("events", 2), r.detail());         // V1 good→alarm, V2 warn→good
        assertEquals(1, notified.size());                     // 통지는 alarm 전이만
        assertEquals("V1", notified.get(0).mac());
        assertEquals("alarm", notified.get(0).state());

        store.rows = List.of(vib("V1", "2026-12-15 09:40:00", 1.0), vib("V2", "2026-12-15 09:59:50", 1.0));
        job.runCycle();                                       // V1 alarm→lost (미수신)
        assertEquals("lost", notified.get(1).state());
        assertEquals(List.of("ok", "ok", "ok"), beats.statuses);
        assertEquals("{\"events\":1}", beats.details.get(2));
    }

    /** 일부러 정지한 센서는 미수신으로 보이되 통지하지 않고, 다시 켰는데 수신이 없으면 통지한다. */
    @Test
    void stoppedSensorIsNotNotifiedUntilRestartedWithoutData() {
        SiteWatchJob job = job();
        store.rows = List.of(vib("V1", "2026-12-15 09:59:50", 1.0));
        job.runCycle();
        store.rows = List.of(new SiteRow("V1", "V1", NOW.minusMinutes(20), "PIEZO", Map.of("SENSING_PERIOD", "60", "MODE", "2"),
                4.5, null, null, 1.0, null, null, List.of()));
        job.runCycle();
        assertEquals("lost", store.state.get("V1"));
        assertEquals(List.of(), notified);
        store.rows = List.of(vib("V1", "2026-12-15 09:40:00", 1.0));
        job.runCycle();
        job.runCycle();
        assertEquals(1, notified.size(), "정지 해제 후 미수신은 한 번만 통지");
    }

    @Test
    void errorIsReportedAndDoesNotThrow() {
        store.failFetch = new IllegalStateException("boom");
        SiteWatchJob.CycleResult r = job().runCycle();
        assertEquals("error", r.status());
        assertEquals(List.of("error"), beats.statuses);
        assertTrue(beats.details.get(0).contains("boom"));
    }

    @Test
    void lockedByOtherProcessSkipsWithoutWriting() {
        lock.held = true;
        store.rows = List.of(vib("V1", "2026-12-15 09:59:50", 1.0));
        assertEquals("skipped", job().runCycle().status());
        assertTrue(store.state.isEmpty());
        assertEquals(List.of(), beats.statuses, "신호는 잠금을 쥔 쪽이 남긴다");
    }

    @Test
    void notifierFailureDoesNotStopOthersOrCycle() {
        List<SiteEvent> second = new ArrayList<>();
        WorkerHeartbeat hb = new WorkerHeartbeat(beats, new ObjectMapper(), "site_watch", 60, 0, () -> 0L);
        SiteWatchJob job = new SiteWatchJob(store, () -> true,
                List.of(e -> { throw new IllegalStateException("smtp"); }, second::add), hb, lock, CLOCK, 180);
        store.rows = List.of(vib("V1", "2026-12-15 09:59:50", 1.0));
        job.runCycle();
        store.rows = List.of(vib("V1", "2026-12-15 09:59:50", 9.0));
        assertEquals("ok", job.runCycle().status());
        assertEquals(1, second.size());
    }

    @Test
    void heartbeatFailureDoesNotBreakCycle() {
        beats.fail = true;
        store.rows = List.of(vib("V1", "2026-12-15 09:59:50", 1.0));
        assertEquals("ok", job().runCycle().status());
        assertEquals("good", store.state.get("V1"));
    }

    @Test
    void requestRecheckCoalescesBurstAndTracksAbnormalLinks() {
        List<Long> delays = new ArrayList<>();
        List<Runnable> tasks = new ArrayList<>();
        SiteWatchJob job = job();
        // 스케줄러 미연결(SITE_WATCH_ENABLED=false) 상태에서는 무시한다.
        job.requestRecheck();
        assertEquals(0, delays.size());

        job.enableRecheck((task, delayMs) -> {
            delays.add(delayMs);
            tasks.add(task);
        });
        store.rows = List.of(vib("V1", "2026-12-15 09:59:50", 1.0), vib("V2", "2026-12-15 09:00:00", 1.0));

        // 첫 요청은 즉시 실행(지연 0ms)
        job.requestRecheck();
        job.requestRecheck(); // 이미 예약돼 있으므로 합친다
        assertEquals(List.of(0L), delays);
        tasks.remove(0).run();
        assertFalse(job.isLinkAbnormal("V1"), "정상 수신 센서는 비정상 집합에 없다");
        assertTrue(job.isLinkAbnormal("V2"), "미수신(lost) 센서는 비정상 집합에 캐시된다");

        // 직전 완료 직후(같은 시각) 여러 요청이 몰려도 2초 뒤 1회만 예약된다
        for (int i = 0; i < 5; i++) job.requestRecheck();
        assertEquals(List.of(0L, SiteWatchJob.RECHECK_MIN_GAP_MS), delays);
        assertEquals(1, tasks.size());
    }

    /** 실시간 이벤트용 최소 지연: DB 저장 전에 판정하지 않도록 기다리고, 더 이른 예약이 있으면 끝난 뒤 한 번 더 판정한다. */
    @Test
    void requestRecheckHonoursMinimumDelayForLiveEvents() {
        List<Long> delays = new ArrayList<>();
        List<Runnable> tasks = new ArrayList<>();
        SiteWatchJob job = job();
        job.enableRecheck((task, delayMs) -> {
            delays.add(delayMs);
            tasks.add(task);
        });
        store.rows = List.of(vib("V1", "2026-12-15 09:59:50", 1.0));

        job.requestRecheck(1_500L);
        assertEquals(List.of(1_500L), delays, "처음이어도 최소 지연만큼 기다린다");
        tasks.remove(0).run();

        // 즉시 판정(0ms)이 예약된 상태에서 실시간 패킷 요청이 오면, 그 판정 뒤 한 번 더 예약된다.
        SiteWatchJob job2 = job();
        List<Long> d2 = new ArrayList<>();
        List<Runnable> t2 = new ArrayList<>();
        job2.enableRecheck((task, delayMs) -> {
            d2.add(delayMs);
            t2.add(task);
        });
        job2.requestRecheck();
        job2.requestRecheck(1_500L);
        assertEquals(List.of(0L), d2);
        t2.remove(0).run();
        assertEquals(List.of(0L, SiteWatchJob.RECHECK_MIN_GAP_MS), d2, "먼저 예약된 판정이 끝나면 한 번 더 판정");
    }

    @Test
    void requestRecheckDuringRunningSchedulesOneFollowUp() {
        List<Long> delays = new ArrayList<>();
        WorkerHeartbeat hb = new WorkerHeartbeat(beats, new ObjectMapper(), "site_watch", 60, 0, () -> 0L);
        final SiteWatchJob[] ref = new SiteWatchJob[1];
        SiteWatchStore reentrantStore = new SiteWatchStore() {
            @Override
            public List<SiteRow> fetchSiteRows() {
                // 실행 도중 새 이벤트가 여러 번 들어오는 상황 재현
                ref[0].requestRecheck();
                ref[0].requestRecheck();
                return List.of(vib("V1", "2026-12-15 09:59:50", 1.0));
            }

            @Override
            public List<SiteEvent> recordSiteStates(List<SensorState> states, LocalDateTime now, int keepDays) {
                return List.of();
            }
        };
        SiteWatchJob job = new SiteWatchJob(reentrantStore, () -> true, List.of(), hb, lock, CLOCK, 180);
        ref[0] = job;
        job.enableRecheck((task, delayMs) -> delays.add(delayMs));
        job.runCycle();
        assertEquals(List.of(SiteWatchJob.RECHECK_MIN_GAP_MS), delays, "실행 중 들어온 요청은 완료 뒤 1회만 예약");
    }

    @Test
    void alertNotifierReasonDistinguishesUltrasonicAndVibration() {
        SiteEvent ultra = new SiteEvent(1L, "U1", "초음파1", "ULTRASONIC", "good", "alarm", "ok", "over", "2026-12-22 16:00:00", "na");
        assertEquals("[초음파 AI] over", AlertNotifier.reason(ultra));

        SiteEvent vibIso = new SiteEvent(2L, "V1", "진동1", "PIEZO", "good", "alarm", "ok", "over", "2026-12-22 16:00:00", "good");
        assertEquals("[ISO SRSS] over", AlertNotifier.reason(vibIso));

        SiteEvent vibBoth = new SiteEvent(3L, "V2", "진동2", "ADXL", "good", "alarm", "ok", "over", "2026-12-22 16:00:00", "over");
        assertEquals("[ISO SRSS] over [AI 이상] 연속 이상 판정", AlertNotifier.reason(vibBoth));

        SiteEvent vibAiOnly = new SiteEvent(4L, "V3", "진동3", "ADXL", "ok", "ai_warn", "ok", "none", "2026-12-22 16:00:00", "over");
        assertEquals("[AI 이상] 연속 이상 판정", AlertNotifier.reason(vibAiOnly));

        SiteEvent lost = new SiteEvent(5L, "U2", "초음파2", "ULTRASONIC", "ok", "lost", "lost", "none", "2026-12-22 16:00:00", "na");
        assertEquals("[연결] 수신 끊김", AlertNotifier.reason(lost));
    }
}
