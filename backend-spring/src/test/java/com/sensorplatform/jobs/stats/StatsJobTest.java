package com.sensorplatform.jobs.stats;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sensorplatform.dsp.Decode;
import com.sensorplatform.dsp.HourlyStats;
import com.sensorplatform.dsp.UltrasonicDb;
import com.sensorplatform.jobs.JobLock;
import com.sensorplatform.jobs.WorkerHeartbeat;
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

        @Override public Map<String, Object> getSetting(String key) { return settings.get(key); }
        @Override public ProfileRow getActiveStatProfile() { return activeProfile; }
        @Override public long createStatProfile(Map<String, Object> s, String note, boolean activate) {
            activeProfile = new ProfileRow(1L, s);
            return 1L;
        }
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
}
