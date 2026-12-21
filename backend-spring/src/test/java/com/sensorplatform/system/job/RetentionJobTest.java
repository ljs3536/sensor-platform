package com.sensorplatform.system.job;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sensorplatform.common.job.JobLock;
import com.sensorplatform.common.job.WorkerHeartbeat;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

/** {@link RetentionJob}. Python {@code test_phase2.test_retention_worker_respects_zero_and_days} 재현 + 일일 1회·잠금 규칙. */
class RetentionJobTest {

    static final class MemStore implements RetentionJob.Store {
        Object setting;
        final List<int[]> calls = new ArrayList<>();
        final Deque<Integer> results = new ArrayDeque<>();

        @Override
        public Object retentionSetting() {
            return setting;
        }

        @Override
        public int deleteExpiredBatch(int days, int limit) {
            calls.add(new int[] {days, limit});
            return results.isEmpty() ? 0 : results.poll();
        }
    }

    /** 바꿀 수 있는 시계(KST). */
    static final class MutableClock extends Clock {
        Instant now;

        MutableClock(LocalDateTime t) {
            set(t);
        }

        void set(LocalDateTime t) {
            now = t.toInstant(ZoneOffset.ofHours(9));
        }

        @Override
        public ZoneId getZone() {
            return ZoneId.of("Asia/Seoul");
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    private final MemStore store = new MemStore();
    private final List<String> beats = new ArrayList<>();
    private final List<Long> sleeps = new ArrayList<>();
    private final MutableClock clock = new MutableClock(LocalDateTime.of(2026, 12, 16, 2, 59, 0));
    private final AtomicLong monoMs = new AtomicLong();
    private boolean lockHeld;

    private RetentionJob job() {
        WorkerHeartbeat hb = new WorkerHeartbeat((n, i, status, d, h) -> beats.add(status + (d == null ? "" : " " + d)),
                new ObjectMapper(), "retention", 60, 300_000, monoMs::get);
        JobLock lock = new JobLock() {
            @Override
            public <T> Optional<T> run(String name, Supplier<T> work) {
                return lockHeld ? Optional.empty() : Optional.ofNullable(work.get());
            }
        };
        return new RetentionJob(store, hb, lock, clock, 3, 1000, () -> false, sleeps::add);
    }

    @Test
    void zeroDaysSkipsAndNinetyDaysDeletes() {
        RetentionJob job = job();
        store.setting = Map.of("days", 0);
        RetentionJob.Result r0 = job.runOnce();
        assertTrue(r0.skipped());
        assertTrue(store.calls.isEmpty());

        store.setting = Map.of("days", 90);
        RetentionJob.Result r1 = job.runOnce();
        assertFalse(r1.skipped());
        assertEquals(1, store.calls.size());
        assertEquals(90, store.calls.get(0)[0]);
        assertEquals(1000, store.calls.get(0)[1]);
    }

    @Test
    void repeatsBatchesUntilShortBatchWithPause() {
        store.setting = Map.of("days", 30);
        store.results.addAll(List.of(1000, 1000, 7));
        RetentionJob.Result r = job().runOnce();
        assertEquals(2007, r.deleted());
        assertEquals(3, r.batches());
        assertEquals(List.of(50L, 50L), sleeps);
    }

    @Test
    void settingParsingFallsBackTo180() {
        RetentionJob job = job();
        store.setting = null;
        assertEquals(180, job.retentionDays());
        store.setting = Map.of("other", 1);
        assertEquals(180, job.retentionDays());
        store.setting = Map.of("days", "abc");
        assertEquals(180, job.retentionDays());
        store.setting = Map.of("days", "45");
        assertEquals(45, job.retentionDays());
        store.setting = Map.of("days", -5);
        assertEquals(0, job.retentionDays());
    }

    @Test
    void runsOncePerDayAtRunHour() {
        store.setting = Map.of("days", 90);
        RetentionJob job = job();
        job.tick();                                        // 02:59 → idle
        assertTrue(store.calls.isEmpty());
        assertEquals("idle {\"lastRun\":\"\"}", beats.get(0));

        clock.set(LocalDateTime.of(2026, 12, 16, 3, 0, 0));
        job.tick();                                        // 03:00 → 실행
        clock.set(LocalDateTime.of(2026, 12, 16, 3, 1, 0));
        job.tick();                                        // 같은 날 다시 안 함
        assertEquals(1, store.calls.size());
        assertEquals("ok {\"lastRun\":\"2026-12-16\",\"deleted\":0}", beats.get(1));

        clock.set(LocalDateTime.of(2026, 12, 17, 3, 0, 0));
        job.tick();                                        // 다음 날 다시
        assertEquals(2, store.calls.size());
    }

    @Test
    void idleBeatIsThrottledButStateChangeIsNot() {
        RetentionJob job = job();
        job.tick();
        monoMs.addAndGet(60_000);
        job.tick();
        assertEquals(1, beats.size(), "같은 idle은 5분 안에 다시 쓰지 않는다");
        monoMs.addAndGet(300_000);
        job.tick();
        assertEquals(2, beats.size());
    }

    @Test
    void lockedByOtherProcessDoesNotDeleteAndDoesNotRetryToday() {
        store.setting = Map.of("days", 90);
        lockHeld = true;
        clock.set(LocalDateTime.of(2026, 12, 16, 3, 0, 0));
        RetentionJob job = job();
        job.tick();
        assertTrue(store.calls.isEmpty());
        assertEquals("2026-12-16", job.lastRunDate());
        lockHeld = false;
        job.tick();
        assertTrue(store.calls.isEmpty());
    }

    @Test
    void errorBeatsErrorAndRetriesWithinTheHour() {
        RetentionJob.Store failing = new RetentionJob.Store() {
            int n;

            @Override
            public Object retentionSetting() {
                if (n++ == 0) throw new IllegalStateException("db down");
                return Map.of("days", 0);
            }

            @Override
            public int deleteExpiredBatch(int days, int limit) {
                return 0;
            }
        };
        WorkerHeartbeat hb = new WorkerHeartbeat((n, i, status, d, h) -> beats.add(status), new ObjectMapper(),
                "retention", 60, 300_000, monoMs::get);
        JobLock lock = new JobLock() {
            @Override
            public <T> Optional<T> run(String name, Supplier<T> work) {
                return Optional.ofNullable(work.get());
            }
        };
        clock.set(LocalDateTime.of(2026, 12, 16, 3, 0, 0));
        RetentionJob job = new RetentionJob(failing, hb, lock, clock, 3, 1000, () -> false, ms -> {});
        job.tick();
        assertEquals(List.of("error"), beats);
        job.tick();
        assertEquals(List.of("error", "ok"), beats);
    }
}
