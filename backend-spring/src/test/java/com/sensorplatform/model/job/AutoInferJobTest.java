package com.sensorplatform.model.job;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sensorplatform.common.error.ApiException;
import com.sensorplatform.common.job.JobLock;
import com.sensorplatform.common.job.WorkerHeartbeat;
import com.sensorplatform.dsp.Decode;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

/** {@link AutoInferJob} 커서 진행, 미등록 장치 스킵, 손상 HEX 스킵, 일시 장애 시 커서 보존 검증. */
class AutoInferJobTest {

    private static String makeUltraHex(float val) {
        byte[] raw = new byte[Decode.ULTRA_FRAME_BYTES];
        raw[8] = 25;
        raw[9] = (byte) 175;
        ByteBuffer bb = ByteBuffer.wrap(raw, 12, Decode.ULTRA_BINS * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < Decode.ULTRA_BINS; i++) bb.putFloat(val);
        return HexFormat.of().formatHex(raw);
    }

    private static final class MemStore implements AutoInferStore {
        boolean enabled = true;
        long cursor = 0;
        final List<Map<String, Object>> packets = new ArrayList<>();
        final Map<String, DeviceTarget> devices = new HashMap<>();
        final Map<Long, ModelRef> models = new HashMap<>();
        final List<Map<String, Object>> inferred = new ArrayList<>();
        ModelRef defModel = new ModelRef(1L, "default", "default", 0.01, "ready");

        @Override public boolean isGloballyEnabled() { return enabled; }
        @Override public long getCursor(String k) { return cursor; }
        @Override public void setCursor(String k, long id) { cursor = Math.max(cursor, id); }
        @Override public List<Map<String, Object>> fetchStablePacketsAfter(long cid, int win, int lim) {
            return packets.stream().filter(p -> ((Number) p.get("id")).longValue() > cid).limit(lim).toList();
        }
        @Override public DeviceTarget findDevice(String mac) { return devices.get(mac); }
        @Override public ModelRef findModelById(long id) { return models.get(id); }
        @Override public ModelRef findDefaultModel() { return defModel; }
        @Override public long recordAutoInfer(long pid, ModelRef m, String mac, double score, boolean anomaly) {
            inferred.add(Map.of("packetId", pid, "mac", mac, "score", score, "anomaly", anomaly));
            return inferred.size();
        }
    }

    @Test
    void infersValidSkipsCorruptAndHaltsOnTransientError() {
        MemStore store = new MemStore();
        store.devices.put("AA11", new AutoInferStore.DeviceTarget("AA11", "센서1", true, null));
        store.packets.add(Map.of("id", 1L, "mac", "AA11", "sensor_type", "ULTRASONIC", "sensor_data_hex", makeUltraHex(0.2f)));
        store.packets.add(Map.of("id", 2L, "mac", "AA11", "sensor_type", "ULTRASONIC", "sensor_data_hex", "BADHEX"));
        store.packets.add(Map.of("id", 3L, "mac", "UNREG", "sensor_type", "ULTRASONIC", "sensor_data_hex", makeUltraHex(0.2f)));
        store.packets.add(Map.of("id", 4L, "mac", "AA11", "sensor_type", "ULTRASONIC", "sensor_data_hex", makeUltraHex(0.3f)));

        WorkerHeartbeat hb = new WorkerHeartbeat((n, i, st, d, h) -> {}, new ObjectMapper(), "auto_infer", 2, 0, () -> 0L);
        JobLock lock = new JobLock() {
            @Override
            public <T> Optional<T> run(String name, java.util.function.Supplier<T> work) {
                return Optional.ofNullable(work.get());
            }
        };

        // 4번 패킷에서 일시 AI 서버 오류 발생 시뮬레이션
        int[] calls = {0};
        AutoInferJob job = new AutoInferJob(store, (fk, feats) -> {
            assertEquals("default", fk);
            assertEquals(Decode.ULTRA_BINS, feats.size());
            calls[0]++;
            if (calls[0] == 2) throw ApiException.upstream(HttpStatus.BAD_GATEWAY, "AI down");
            return 0.02;
        }, hb, lock, 3, 20, 100.0, () -> false, ms -> {});

        Map<String, Object> res = job.runOnce();
        assertEquals(1, res.get("inferred"));
        assertEquals(2, res.get("skipped")); // 2(손상) + 3(미등록)
        assertEquals(Boolean.TRUE, res.get("halted"));
        assertEquals(3L, store.cursor); // 4번은 재시도해야 하므로 커서는 3에 정지!
        assertEquals(1, store.inferred.size());
        assertEquals(Boolean.TRUE, store.inferred.get(0).get("anomaly"));
    }

    /** 이름 없는 장치: 공용 기본 모델로는 추론하지 않고, 모델을 직접 적용했으면 그 모델로 추론한다. */
    @Test
    void unnamedDeviceInfersOnlyWithAssignedModel() {
        MemStore store = new MemStore();
        store.models.put(7L, new AutoInferStore.ModelRef(7L, "전용", "m_own", 0.5, "ready"));
        store.devices.put("NONAME", new AutoInferStore.DeviceTarget("NONAME", "", true, null));
        store.devices.put("ASSIGNED", new AutoInferStore.DeviceTarget("ASSIGNED", "", true, 7L));
        store.packets.add(Map.of("id", 1L, "mac", "NONAME", "sensor_type", "ULTRASONIC", "sensor_data_hex", makeUltraHex(0.2f)));
        store.packets.add(Map.of("id", 2L, "mac", "ASSIGNED", "sensor_type", "ULTRASONIC", "sensor_data_hex", makeUltraHex(0.2f)));
        WorkerHeartbeat hb = new WorkerHeartbeat((n, i, st, d, h) -> {}, new ObjectMapper(), "auto_infer", 2, 0, () -> 0L);
        JobLock lock = new JobLock() {
            @Override
            public <T> Optional<T> run(String name, java.util.function.Supplier<T> work) {
                return Optional.ofNullable(work.get());
            }
        };
        AutoInferJob job = new AutoInferJob(store, (fk, feats) -> {
            assertEquals("m_own", fk);
            return 0.1;
        }, hb, lock, 3, 20, 100.0, () -> false, ms -> {});
        Map<String, Object> res = job.runOnce();
        assertEquals(1, res.get("inferred"));
        assertEquals(1, res.get("skipped"));
        assertEquals("ASSIGNED", store.inferred.get(0).get("mac"));
    }

    /** 현장 상태 재판정은 센서의 이상 여부가 바뀔 때만 요청한다(정상 결과가 이어지면 요청하지 않음). */
    @Test
    void siteRecheckOnlyWhenAnomalyFlips() {
        MemStore store = new MemStore();
        store.devices.put("AA11", new AutoInferStore.DeviceTarget("AA11", "센서1", true, null));
        WorkerHeartbeat hb = new WorkerHeartbeat((n, i, st, d, h) -> {}, new ObjectMapper(), "auto_infer", 2, 0, () -> 0L);
        JobLock lock = new JobLock() {
            @Override
            public <T> Optional<T> run(String name, java.util.function.Supplier<T> work) {
                return Optional.ofNullable(work.get());
            }
        };
        double[] score = {0.001};
        int[] rechecks = {0};
        AutoInferJob job = new AutoInferJob(store, (fk, feats) -> score[0], hb, lock, 3, 20, 100.0, () -> false, ms -> {},
                () -> rechecks[0]++);
        long[] id = {0};
        Runnable add = () -> store.packets.add(Map.of("id", ++id[0], "mac", "AA11", "sensor_type", "ULTRASONIC",
                "sensor_data_hex", makeUltraHex(0.2f)));

        add.run(); job.runOnce();
        assertEquals(1, rechecks[0], "처음 본 센서는 한 번 요청");
        add.run(); add.run(); job.runOnce();
        assertEquals(1, rechecks[0], "정상이 이어지면 요청하지 않음");
        score[0] = 0.5; add.run(); job.runOnce();
        assertEquals(2, rechecks[0], "정상→이상 전환 시 요청");
        add.run(); job.runOnce();
        assertEquals(2, rechecks[0], "이상이 이어지면 요청하지 않음");
        score[0] = 0.001; add.run(); job.runOnce();
        assertEquals(3, rechecks[0], "이상→정상 전환 시 요청");
    }
}
