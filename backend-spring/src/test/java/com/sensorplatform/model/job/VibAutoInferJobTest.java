package com.sensorplatform.model.job;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sensorplatform.common.error.ApiException;
import com.sensorplatform.common.job.JobLock;
import com.sensorplatform.common.job.WorkerHeartbeat;
import com.sensorplatform.dsp.DspSettings;
import com.sensorplatform.dsp.VibFeatures;
import com.sensorplatform.dsp.VibrationEngine;
import com.sensorplatform.model.service.VibModelService;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

/**
 * {@link VibAutoInferJob}: ADXL 세트는 마지막 축에서 1회만 추론, 미완성 세트는 유예 동안 대기 후 버림,
 * 유휴(SRSS 미달) 건너뜀, 400 영구 건너뜀, 일시 장애 시 커서 보존, PIEZO 패킷 단위 추론.
 */
class VibAutoInferJobTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    static String hex(double hz, double amp, long seed, int n, double fs) {
        Random r = new Random(seed);
        ByteBuffer bb = ByteBuffer.allocate(n * 2).order(ByteOrder.BIG_ENDIAN);
        for (int i = 0; i < n; i++) {
            bb.putShort((short) Math.round(amp * Math.sin(2 * Math.PI * hz * i / fs) + r.nextGaussian() * 2.0));
        }
        return HexFormat.of().formatHex(bb.array());
    }

    static Map<String, Object> adxl(long id, String mac, String axis, String setKey, double amp) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("id", id);
        r.put("mac", mac);
        r.put("sensor_type", "ADXL");
        r.put("axis", axis);
        r.put("set_key", setKey);
        r.put("sample_rate", 15);
        r.put("sample_count", 512);
        r.put("sensor_data_hex", hex(120, amp, id, 512, 3200));
        r.put("age_s", 10.0);
        return r;
    }

    static Map<String, Object> piezo(long id, String mac) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("id", id);
        r.put("mac", mac);
        r.put("sensor_type", "PIEZO");
        r.put("axis", "");
        r.put("set_key", "");
        r.put("sample_rate", 25600);
        r.put("sample_count", 8192);
        r.put("acq_status", "1");
        r.put("sensor_data_hex", hex(300, 800, id, 8192, 25600));
        r.put("age_s", 10.0);
        return r;
    }

    private static final class Mem implements VibAutoInferStore {
        Map<String, Object> settings = new HashMap<>();
        long cursor = 0;
        final List<Map<String, Object>> packets = new ArrayList<>();
        final Map<String, Target> targets = new HashMap<>();
        final List<Map<String, Object>> inferred = new ArrayList<>();

        @Override public Map<String, Object> vibSettings() { return settings; }
        @Override public long getCursor(String k) { return cursor; }
        @Override public void setCursor(String k, long id) { cursor = Math.max(cursor, id); }
        @Override public List<Map<String, Object>> fetchStableVibPacketsAfter(long cid, int win, int lim) {
            return packets.stream().filter(p -> ((Number) p.get("id")).longValue() > cid).limit(lim).toList();
        }
        @Override public Map<String, Object> loadPacket(long id) {
            return packets.stream().filter(p -> ((Number) p.get("id")).longValue() == id).findFirst().orElse(null);
        }
        @Override public List<Map<String, Object>> loadSetPackets(String mac, String setKey) {
            return packets.stream().filter(p -> setKey.equals(p.get("set_key")) && mac.equals(p.get("mac"))).toList();
        }
        @Override public Target findTarget(String mac, String type) { return targets.get(mac + "|" + type); }
        @Override public long recordAutoInfer(long pid, String setKey, Target t, double score, boolean anomaly, String detail) {
            Map<String, Object> m = new HashMap<>();
            m.put("packetId", pid);
            m.put("setKey", setKey);
            m.put("anomaly", anomaly);
            inferred.add(m);
            return inferred.size();
        }
    }

    static String config(String type, Map<String, Map<String, Object>> rows) throws Exception {
        Map<String, Object> cfg = VibFeatures.buildConfig(type, VibrationEngine.defaultStatProfileSettings(DspSettings.factory()),
            List.of(new VibFeatures.Measurement(type, rows)), null);
        return MAPPER.writeValueAsString(cfg);
    }

    static VibAutoInferStore.Target target(String mac, String type, String cfg) {
        return new VibAutoInferStore.Target(mac, type, true, true, 5L, "vib", "m_vib", 1.0, "ready", cfg);
    }

    private VibAutoInferJob job(Mem store, VibAutoInferJob.InferClient client) {
        WorkerHeartbeat hb = new WorkerHeartbeat((n, i, st, d, h) -> {}, MAPPER, "auto_infer_vib", 2, 0, () -> 0L);
        JobLock lock = new JobLock() {
            @Override
            public <T> Optional<T> run(String name, Supplier<T> work) {
                return Optional.ofNullable(work.get());
            }
        };
        return new VibAutoInferJob(store, client, hb, lock, MAPPER, 0, 20, 1000.0, () -> false, ms -> {});
    }

    @Test
    void adxlSetInferredOnceOnLastAxisAndIncompleteSetWaitsThenDrops() throws Exception {
        Mem store = new Mem();
        store.settings.put("minSrssMmS", 0.0);
        store.settings.put("incompleteGraceS", 60.0);
        Map<String, Map<String, Object>> proto = new LinkedHashMap<>();
        proto.put("X", adxl(1, "AA", "X", "s1", 256));
        proto.put("Y", adxl(2, "AA", "Y", "s1", 128));
        proto.put("Z", adxl(3, "AA", "Z", "s1", 64));
        store.targets.put("AA|ADXL", target("AA", "ADXL", config("ADXL", proto)));
        store.packets.addAll(proto.values());
        store.packets.add(adxl(4, "AA", "X", "s2", 256)); // 미완성 세트(Y·Z 아직)
        store.packets.add(adxl(5, "ZZ", "X", "s9", 256)); // 지정 없는 장치

        List<Integer> channels = new ArrayList<>();
        VibAutoInferJob job = job(store, (fk, f) -> {
            channels.add(f.size());
            return new VibModelService.InferResult(1.5, Map.of("channels", Map.of()));
        });
        Map<String, Object> r1 = job.runOnce();
        assertEquals(1, store.inferred.size(), "세트 s1은 1번만");
        assertEquals(3L, store.inferred.get(0).get("packetId"), "대표 패킷 = 마지막 축");
        assertEquals("s1", store.inferred.get(0).get("setKey"));
        assertEquals(true, store.inferred.get(0).get("anomaly"));
        assertEquals(List.of(3), channels);
        assertEquals(true, r1.get("waiting"));
        assertEquals(3L, store.cursor, "미완성 세트 앞에서 대기");

        // 유예 시간이 지나면 버리고 지나간다
        store.packets.get(3).put("age_s", 61.0);
        job.runOnce();
        assertEquals(5L, store.cursor);
        assertEquals(1, store.inferred.size());
    }

    @Test
    void idleSkipsAndBadRequestSkipsButTransientHalts() throws Exception {
        Mem store = new Mem();
        Map<String, Object> p1 = piezo(10, "PP");
        Map<String, Map<String, Object>> rows = new LinkedHashMap<>();
        rows.put("PIEZO", p1);
        store.targets.put("PP|PIEZO", target("PP", "PIEZO", config("PIEZO", rows)));
        store.packets.add(p1);
        store.packets.add(piezo(11, "PP"));
        store.packets.add(piezo(12, "PP"));

        // 1) 유휴 기준을 아주 크게 → 모두 유휴로 건너뜀
        store.settings.put("minSrssMmS", 99.0);
        VibAutoInferJob idleJob = job(store, (fk, f) -> fail("유휴 표본은 추론하지 않는다"));
        Map<String, Object> r = idleJob.runOnce();
        assertEquals(3, r.get("idle"));
        assertEquals(12L, store.cursor);

        // 2) 400은 건너뛰고, 502는 커서를 멈춘다
        store.cursor = 9;
        store.settings.put("minSrssMmS", 0.0);
        int[] calls = {0};
        VibAutoInferJob j = job(store, (fk, f) -> {
            calls[0]++;
            assertEquals(1, f.size(), "PIEZO는 1채널");
            if (calls[0] == 1) throw ApiException.badRequest("length mismatch");
            if (calls[0] == 2) return new VibModelService.InferResult(0.4, null);
            throw ApiException.upstream(HttpStatus.BAD_GATEWAY, "AI down");
        });
        Map<String, Object> r2 = j.runOnce();
        assertEquals(true, r2.get("halted"));
        assertEquals(11L, store.cursor, "12번에서 일시 장애 → 11까지만 전진");
        assertEquals(1, store.inferred.size());
        assertEquals(false, store.inferred.get(0).get("anomaly"));
    }

    @Test
    void globalSwitchOffAdvancesWithoutInferring() throws Exception {
        Mem store = new Mem();
        store.settings.put("enabled", false);
        store.packets.add(piezo(1, "PP"));
        Map<String, Object> r = job(store, (fk, f) -> fail("꺼짐")).runOnce();
        assertEquals(1, r.get("skipped"));
        assertEquals(1L, store.cursor);
    }
}
