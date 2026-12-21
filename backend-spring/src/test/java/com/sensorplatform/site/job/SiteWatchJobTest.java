package com.sensorplatform.site.job;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
}
