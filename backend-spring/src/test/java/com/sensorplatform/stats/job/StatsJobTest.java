package com.sensorplatform.stats.job;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sensorplatform.common.job.JobLock;
import com.sensorplatform.common.job.WorkerHeartbeat;
import com.sensorplatform.dsp.Decode;
import com.sensorplatform.dsp.HourlyStats;
import com.sensorplatform.dsp.UltrasonicDb;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** {@link StatsJob} 초음파/진동 버킷 재계산 및 설정 해시 변경 시 전체 재계산 검증. */
class StatsJobTest {

    private static String makeUltraHex(float ampVal) {
        byte[] raw = new byte[Decode.ULTRA_FRAME_BYTES];
        raw[8] = 25; // startKhz
        raw[9] = (byte) 175; // stepHz
        ByteBuffer bb = ByteBuffer.wrap(raw, 12, Decode.ULTRA_BINS * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < Decode.ULTRA_BINS; i++) {
            bb.putFloat(i == 114 ? ampVal * 10.0f : ampVal);
        }
        return HexFormat.of().formatHex(raw);
    }

    private static final class MemStatsStore implements StatsStore {
        final Map<String, Map<String, Object>> settings = new HashMap<>();
        final Map<String, String> meta = new HashMap<>();
        final Map<String, Long> cursors = new HashMap<>();
        final List<Map<String, Object>> packets = new ArrayList<>();
        final Map<String, Map<String, Object>> ultraStats = new LinkedHashMap<>();
        final Map<String, Map<String, Object>> measurements = new LinkedHashMap<>();
        ProfileRow activeProfile;
        int ultraResets;
        /** 통계 제외 규칙을 흉내 낸 제외 패킷 id(JdbcStatsStore의 NOT EXISTS 조건 대신). */
        final java.util.Set<Long> excludedIds = new java.util.HashSet<>();

        @Override public Map<String, Object> getSetting(String key) { return settings.get(key); }
        @Override public ProfileRow getActiveStatProfile() { return activeProfile; }
        final List<String> notes = new ArrayList<>();
        @Override public long createStatProfile(Map<String, Object> s, String note, boolean activate) {
            notes.add(note);
            activeProfile = new ProfileRow(notes.size(), s);
            return notes.size();
        }
        @Override public boolean hasStatProfileWithNote(String note) { return notes.contains(note); }
        @Override public String getStatMeta(String table, String key) { return meta.getOrDefault(table + "." + key, ""); }
        @Override public void setStatMeta(String table, String key, String value) { meta.put(table + "." + key, value); }
        @Override public long getCursor(String k) { return cursors.getOrDefault(k, 0L); }
        @Override public void setCursor(String k, long id) { cursors.put(k, Math.max(getCursor(k), id)); }
        @Override public void resetUltrasonicStats(String k) { ultraStats.clear(); cursors.remove(k); ultraResets++; }
        @Override public void resetVibrationStats(long pid, String k) { measurements.clear(); cursors.remove(k); }
        @Override public List<Map<String, Object>> fetchStablePacketsAfter(long cid, int win, int lim, List<String> types) {
            List<Map<String, Object>> out = new ArrayList<>();
            for (Map<String, Object> p : packets) {
                if (((Number) p.get("id")).longValue() > cid && types.contains(String.valueOf(p.get("sensor_type")))) {
                    out.add(p);
                }
            }
            return out;
        }
        @Override public List<Map<String, Object>> fetchUltraBucketRows(String mac, String s, String e) {
            return packets.stream()
                .filter(p -> mac.equals(p.get("mac")) && "ULTRASONIC".equals(p.get("sensor_type")))
                .filter(p -> !excludedIds.contains(((Number) p.get("id")).longValue()))
                .filter(p -> {
                    String at = String.valueOf(p.get("received_at"));
                    return at.compareTo(s) >= 0 && at.compareTo(e) < 0;
                })
                .toList();
        }
        @Override public List<Map<String, Object>> fetchVibeBucketRows(String mac, String st, String s, String e) {
            return List.of();
        }
        @Override public void upsertUltraStat(Map<String, Object> agg, String computedAt) {
            ultraStats.put(agg.get("mac") + "|" + agg.get("hour"), agg);
        }
        @Override public void upsertMeasurement(Map<String, Object> agg, String computedAt) {
            measurements.put(agg.get("mac") + "|" + agg.get("hour"), agg);
        }
        @Override public void syncDeviceLastMeasurement(String mac, long profileId) {}
        @Override public boolean isNamedLockInUse(String lockName) { return false; }
        @Override public String findRebuildTargetFromHeartbeat() { return ""; }
        @Override public void deleteUltraStat(String mac, String hour) { ultraStats.remove(mac + "|" + hour); }
        @Override public void deleteMeasurement(long profileId, String mac, String sensorType, String hour) {
            measurements.remove(mac + "|" + hour);
        }
        final List<RecomputeItem> queue = new ArrayList<>();
        @Override public List<RecomputeItem> fetchRecompute(int limit) {
            return new ArrayList<>(queue.subList(0, Math.min(limit, queue.size())));
        }
        @Override public void ackRecompute(RecomputeItem item) { queue.remove(item); }
        @Override public long countRecompute() { return queue.size(); }
    }

    @Test
    void ultrasonicIncrementalAndConfigHashAutoRebuild() {
        MemStatsStore store = new MemStatsStore();
        store.packets.add(Map.of(
            "id", 1L, "mac", "AA11", "sensor_type", "ULTRASONIC",
            "received_at", "2026-12-16 10:15:00.000", "sensor_data_hex", makeUltraHex(0.5f)
        ));
        ObjectMapper om = new ObjectMapper();
        WorkerHeartbeat hb = new WorkerHeartbeat((n, i, st, d, h) -> {}, om, "stats", 60, 0, () -> 0L);
        WorkerHeartbeat rbhb = new WorkerHeartbeat((n, i, st, d, h) -> {}, om, "stats_rebuild", 60, 0, () -> 0L);
        JobLock lock = new JobLock() {
            @Override
            public <T> Optional<T> run(String name, java.util.function.Supplier<T> work) {
                return Optional.ofNullable(work.get());
            }
        };
        Clock clock = Clock.fixed(Instant.parse("2026-12-16T01:30:00Z"), ZoneId.of("Asia/Seoul"));

        StatsJob job = new StatsJob(store, hb, rbhb, lock, clock, 3, () -> false);
        Map<String, Object> res1 = job.updateUltrasonic(false);
        assertEquals(1, res1.get("buckets_updated"));
        assertEquals(1L, store.getCursor(HourlyStats.ULTRA_CURSOR_KEY));
        assertEquals(0, store.ultraResets);
        double peak1 = ((Number) store.ultraStats.get("AA11|2026-12-16 10:00:00.000").get("peak_db")).doubleValue();

        // dB 오프셋을 +10 변경하면 다음 증분 주기에 config_hash 불일치를 감지해 자동 전체 재집계
        store.settings.put(UltrasonicDb.SETTING_KEY, Map.of("offset_db", UltrasonicDb.DEFAULT_OFFSET_DB + 10.0, "corrections", List.of()));
        Map<String, Object> res2 = job.updateUltrasonic(false);
        assertEquals(Boolean.TRUE, res2.get("full_rebuild"));
        assertEquals(1, store.ultraResets);
        double peak2 = ((Number) store.ultraStats.get("AA11|2026-12-16 10:00:00.000").get("peak_db")).doubleValue();
        assertTrue(Math.abs(peak2 - peak1) > 1.0);
        job.shutdown();
    }

    private static JobLock passLock() {
        return new JobLock() {
            @Override
            public <T> Optional<T> run(String name, java.util.function.Supplier<T> work) {
                return Optional.ofNullable(work.get());
            }
        };
    }

    @Test
    void partialRecomputeRemovesAndRestoresBucket() {
        MemStatsStore store = new MemStatsStore();
        store.packets.add(Map.of("id", 1L, "mac", "AA11", "sensor_type", "ULTRASONIC",
            "received_at", "2026-12-16 10:15:00.000", "sensor_data_hex", makeUltraHex(0.5f)));
        store.packets.add(Map.of("id", 2L, "mac", "AA11", "sensor_type", "ULTRASONIC",
            "received_at", "2026-12-16 10:40:00.000", "sensor_data_hex", makeUltraHex(2.0f)));
        store.packets.add(Map.of("id", 3L, "mac", "AA11", "sensor_type", "ULTRASONIC",
            "received_at", "2026-12-16 11:10:00.000", "sensor_data_hex", makeUltraHex(1.0f)));
        ObjectMapper om = new ObjectMapper();
        WorkerHeartbeat hb = new WorkerHeartbeat((n, i, st, d, h) -> {}, om, "stats", 60, 0, () -> 0L);
        Clock clock = Clock.fixed(Instant.parse("2026-12-16T03:30:00Z"), ZoneId.of("Asia/Seoul"));
        StatsJob job = new StatsJob(store, hb, hb, passLock(), clock, 3, () -> false);
        job.updateUltrasonic(false);
        String h10 = "2026-12-16 10:00:00.000";
        String h11 = "2026-12-16 11:00:00.000";
        Map<String, Object> orig10 = new HashMap<>(store.ultraStats.get("AA11|" + h10));
        Map<String, Object> orig11 = new HashMap<>(store.ultraStats.get("AA11|" + h11));

        // 단건 제외(id 2) → 10시 버킷만 다시 계산되고 값이 바뀜, 11시는 그대로
        store.excludedIds.add(2L);
        store.queue.add(new StatsStore.RecomputeItem("AA11", "ULTRASONIC", h10, "2026-12-16 12:00:00.000"));
        Map<String, Object> r1 = job.drainRecompute();
        assertEquals(1, r1.get("buckets"));
        assertEquals(0, store.queue.size());
        assertNotEquals(orig10.get("peak_db"), store.ultraStats.get("AA11|" + h10).get("peak_db"));
        assertEquals(orig11, store.ultraStats.get("AA11|" + h11));

        // 그 시간대 패킷 전부 제외 → 행 삭제
        store.excludedIds.add(1L);
        store.queue.add(new StatsStore.RecomputeItem("AA11", "ULTRASONIC", h10, "2026-12-16 12:01:00.000"));
        Map<String, Object> r2 = job.drainRecompute();
        assertEquals(1, r2.get("removed"));
        assertFalse(store.ultraStats.containsKey("AA11|" + h10));

        // 규칙 삭제(복원) → 원래 값과 같음(계산 시각 제외)
        store.excludedIds.clear();
        store.queue.add(new StatsStore.RecomputeItem("AA11", "ULTRASONIC", h10, "2026-12-16 12:02:00.000"));
        job.drainRecompute();
        Map<String, Object> restored = store.ultraStats.get("AA11|" + h10);
        assertNotNull(restored);
        for (Map.Entry<String, Object> e : orig10.entrySet()) {
            if (e.getKey().contains("computed")) continue;
            assertEquals(e.getValue(), restored.get(e.getKey()), "복원 값 " + e.getKey());
        }
        assertEquals(0L, (Long) job.status().get("recompute_pending"));
        job.shutdown();
    }

    @Test
    void engineSwitchProfileCreatedOnceAndCycleRunsHourly() throws Exception {
        MemStatsStore store = new MemStatsStore();
        store.activeProfile = new StatsStore.ProfileRow(9L, Map.of("g_per_lsb", 0.004));
        ObjectMapper om = new ObjectMapper();
        WorkerHeartbeat hb = new WorkerHeartbeat((n, i, st, d, h) -> {}, om, "stats", 60, 0, () -> 0L);
        Clock clock = Clock.fixed(Instant.parse("2026-12-16T01:30:00Z"), ZoneId.of("Asia/Seoul"));
        StatsJob job = new StatsJob(store, hb, hb, passLock(), clock, 3, () -> false);

        job.starting();
        job.starting();
        assertEquals(List.of(StatsJob.ENGINE_SWITCH_NOTE), store.notes, "엔진 전환 기준은 한 번만");
        assertEquals(Map.of("g_per_lsb", 0.004), store.activeProfile.settings(), "이전 활성 기준 설정을 그대로 복사");

        // 이번 시(10시)에 이미 갱신했으면 증분 계산을 건너뛴다(설정 해시도 같으면)
        Thread.sleep(300); // 재집계 스레드 종료 대기
        store.meta.put("stat_meta.updated_at", "2026-12-16 10:05:00.000");
        store.meta.put("ultra_stat_meta.updated_at", "2026-12-16 10:05:00.000");
        store.meta.put("ultra_stat_meta.config_hash", HourlyStats.ultraConfigHash(UltrasonicDb.defaultConfig()));
        store.packets.add(Map.of("id", 5L, "mac", "AA11", "sensor_type", "ULTRASONIC",
            "received_at", "2026-12-16 10:15:00.000", "sensor_data_hex", makeUltraHex(0.5f)));
        job.runCycle();
        assertEquals(0L, store.getCursor(HourlyStats.ULTRA_CURSOR_KEY), "같은 시간대에는 다시 계산하지 않음");

        // 정각이 지난 뒤(이전 갱신이 9시)면 계산
        store.meta.put("ultra_stat_meta.updated_at", "2026-12-16 09:59:00.000");
        job.runCycle();
        assertEquals(5L, store.getCursor(HourlyStats.ULTRA_CURSOR_KEY));
        job.shutdown();
    }
}
