package com.sensorplatform.dsp;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.Test;

/** 진동 AI 특징(Phase E): 격자 크기·결정성·g 환산·주파수 위치·Fs 불일치 거부·스냅샷 고정. */
class VibFeaturesTest {

    static final double FS_ADXL = 3200.0;

    /** int16 빅엔디안 HEX. */
    static String hex(double[] counts) {
        ByteBuffer bb = ByteBuffer.allocate(counts.length * 2).order(ByteOrder.BIG_ENDIAN);
        for (double c : counts) bb.putShort((short) Math.max(-32768, Math.min(32767, Math.round(c))));
        return HexFormat.of().formatHex(bb.array());
    }

    /** 주파수 hz, 진폭 amp(Count)의 사인 + 잡음. */
    static double[] wave(int n, double fs, double hz, double amp, long seed) {
        Random r = new Random(seed);
        double[] x = new double[n];
        for (int i = 0; i < n; i++) x[i] = amp * Math.sin(2 * Math.PI * hz * i / fs) + r.nextGaussian() * 2.0;
        return x;
    }

    static Map<String, Object> adxlRow(long id, String axis, double[] counts, Object rateCode) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("id", id);
        r.put("mac", "AA00");
        r.put("sensor_type", "ADXL");
        r.put("axis", axis);
        r.put("sample_rate", rateCode);
        r.put("sample_count", counts.length);
        r.put("sensor_data_hex", hex(counts));
        r.put("set_key", "S" + id);
        return r;
    }

    static VibFeatures.Measurement adxlSet(double hz, double amp, long seed, Object rateCode) {
        Map<String, Map<String, Object>> rows = new LinkedHashMap<>();
        rows.put("X", adxlRow(seed * 3, "X", wave(2048, FS_ADXL, hz, amp, seed), rateCode));
        rows.put("Y", adxlRow(seed * 3 + 1, "Y", wave(2048, FS_ADXL, hz, amp / 2, seed + 100), rateCode));
        rows.put("Z", adxlRow(seed * 3 + 2, "Z", wave(2048, FS_ADXL, hz, amp / 4, seed + 200), rateCode));
        return new VibFeatures.Measurement("ADXL", rows);
    }

    static Map<String, Object> statSettings() {
        return VibrationEngine.defaultStatProfileSettings(DspSettings.factory());
    }

    @Test
    void adxlFeaturesHaveFixedGridAndPeakAtSignalFrequency() {
        VibFeatures.Measurement m = adxlSet(120.0, 256.0, 1, 15);
        Map<String, Object> cfg = VibFeatures.buildConfig("ADXL", statSettings(), List.of(m), 7L);
        assertEquals(1000.0, (double) cfg.get("fMaxHz"), 1e-9, "LPF 1000Hz가 주파수 상한");
        int bins = (int) cfg.get("bins");
        assertEquals(0, bins % 16);
        assertTrue(bins >= VibFeatures.MIN_BINS && bins <= VibFeatures.MAX_BINS, "bins=" + bins);
        assertEquals("512", ((Map<?, ?>) cfg.get("psd")).get("segment"), "2048샘플 → 512 세그먼트(평균 7회)");
        assertEquals(7L, cfg.get("statProfileId"));

        List<List<Double>> f = VibFeatures.features(m, cfg);
        assertEquals(3, f.size());
        for (List<Double> ch : f) assertEquals(bins, ch.size());
        int peak = argmax(f.get(0));
        double peakHz = (peak + 0.5) * 1000.0 / bins;
        assertEquals(120.0, peakHz, 1000.0 / bins * 1.5, "X축 최대 대역이 120Hz 근처");
        // X > Y > Z 진폭 순서가 같은 대역 값에 남는다(g 환산 후 log10 PSD)
        assertTrue(f.get(0).get(peak) > f.get(1).get(peak) && f.get(1).get(peak) > f.get(2).get(peak));
        // 결정성
        assertEquals(f, VibFeatures.features(m, cfg));
    }

    @Test
    void gPerLsbSnapshotScalesFeaturesInLogDomain() {
        VibFeatures.Measurement m = adxlSet(120.0, 256.0, 2, 15);
        Map<String, Object> s1 = statSettings();
        Map<String, Object> cfg1 = VibFeatures.buildConfig("ADXL", s1, List.of(m), null);
        Map<String, Object> s2 = statSettings();
        s2.put("g_per_lsb", 2.0 / 256.0);
        Map<String, Object> cfg2 = VibFeatures.buildConfig("ADXL", s2, List.of(m), null);
        List<List<Double>> a = VibFeatures.features(m, cfg1);
        List<List<Double>> b = VibFeatures.features(m, cfg2);
        int peak = argmax(a.get(0));
        // PSD는 진폭 제곱 → g/LSB 2배면 log10 값이 log10(4)만큼 커진다
        assertEquals(Math.log10(4.0), b.get(0).get(peak) - a.get(0).get(peak), 1e-6);

        // 스냅샷 고정: 전역 설정 맵을 바꿔도 이미 만든 cfg 결과는 같다
        s1.put("g_per_lsb", 10.0);
        assertEquals(a, VibFeatures.features(m, cfg1));
    }

    @Test
    void rejectsPacketsThatCannotReachTrainedFrequencyRange() {
        VibFeatures.Measurement train = adxlSet(120.0, 256.0, 3, 15);   // 3200Hz
        Map<String, Object> cfg = VibFeatures.buildConfig("ADXL", statSettings(), List.of(train), null);
        VibFeatures.Measurement slow = adxlSet(120.0, 256.0, 4, 13);    // 0x0D = 800Hz → Nyquist 400Hz < 1000Hz
        DspError e = assertThrows(DspError.class, () -> VibFeatures.features(slow, cfg));
        assertTrue(e.getMessage().contains("Fs"), e.getMessage());
        Map<String, Map<String, Object>> piezo = new LinkedHashMap<>();
        piezo.put("PIEZO", adxlRow(1, "", wave(2048, 25600, 120, 100, 5), 25600));
        assertThrows(DspError.class, () -> VibFeatures.features(new VibFeatures.Measurement("PIEZO", piezo), cfg));
    }

    @Test
    void piezoSingleChannelAndIdleSrss() {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", 9L);
        row.put("mac", "BB00");
        row.put("sensor_type", "PIEZO");
        row.put("sample_rate", 25600);
        row.put("sample_count", 4096);
        row.put("acq_status", "1");
        row.put("sensor_data_hex", hex(wave(4096, 25600, 400, 500, 9)));
        Map<String, Map<String, Object>> rows = new LinkedHashMap<>();
        rows.put("PIEZO", row);
        VibFeatures.Measurement m = new VibFeatures.Measurement("PIEZO", rows);
        Map<String, Object> cfg = VibFeatures.buildConfig("PIEZO", statSettings(), List.of(m), null);
        List<List<Double>> f = VibFeatures.features(m, cfg);
        assertEquals(1, f.size());
        assertEquals(List.of("PIEZO"), cfg.get("channels"));
        assertTrue(VibFeatures.srssMms(m, cfg) > 0);

        // 거의 정지(잡음만): SRSS가 크게 작다
        Map<String, Object> quiet = new LinkedHashMap<>(row);
        quiet.put("sensor_data_hex", hex(wave(4096, 25600, 400, 0, 10)));
        Map<String, Map<String, Object>> qrows = new LinkedHashMap<>();
        qrows.put("PIEZO", quiet);
        assertTrue(VibFeatures.srssMms(new VibFeatures.Measurement("PIEZO", qrows), cfg) < VibFeatures.srssMms(m, cfg) / 10);
    }

    @Test
    void gridAveragesAndInterpolates() {
        double[] f = {0, 10, 20, 30, 40};
        double[] d = {1, 2, 3, 4, 5};
        double[] g = VibFeatures.toGrid(f, d, 40, 2); // [0,20) → (1+2)/2, [20,40) → (3+4)/2
        assertArrayEquals(new double[] {1.5, 3.5}, g, 1e-12);
        double[] fine = VibFeatures.toGrid(f, d, 40, 8); // 5Hz 칸
        assertEquals(1.0, fine[0], 1e-12);  // [0,5)에 0Hz 점 1개
        assertEquals(1.75, fine[1], 1e-12); // [5,10)에 점 없음 → 중심 7.5Hz 선형 보간
    }

    @Test
    void hokoUsesGWaveformSnapshot() {
        VibFeatures.Measurement m = adxlSet(120.0, 256.0, 11, 15);
        Map<String, Object> s = statSettings();
        Map<String, Object> cfg = VibFeatures.buildConfig("ADXL", VibFeatures.ARCH_HOKO, s, List.of(m), 3L);
        assertEquals("vib_hoko", cfg.get("arch"));
        assertEquals("wave", cfg.get("input"));
        assertEquals(FS_ADXL, (double) cfg.get("fsHz"), 1e-9);
        assertEquals(2048, cfg.get("samples"));
        assertEquals(1.0 / 256.0, (double) cfg.get("gPerCount"), 1e-12);

        List<List<Double>> f = VibFeatures.features(m, cfg);
        assertEquals(3, f.size());
        assertEquals(2048, f.get(0).size());
        // DC 제거 + g 환산: 평균 0, 진폭 256 Count ≈ 1 g
        double mean = f.get(0).stream().mapToDouble(Double::doubleValue).average().orElse(1);
        double max = f.get(0).stream().mapToDouble(Double::doubleValue).max().orElse(0);
        assertEquals(0.0, mean, 1e-4);
        assertEquals(1.0, max, 0.05);
        // float 표현(짧은 십진수)이어도 결정적
        assertEquals(f, VibFeatures.features(m, cfg));
        // 스냅샷 고정: 전역 g_per_lsb를 바꿔도 결과 동일
        s.put("g_per_lsb", 1.0);
        assertEquals(f, VibFeatures.features(m, cfg));
    }

    @Test
    void hokoRejectsShortPacketsAndOtherFs() {
        Map<String, Map<String, Object>> rows = new LinkedHashMap<>();
        for (String ax : List.of("X", "Y", "Z")) rows.put(ax, adxlRow(1, ax, wave(256, FS_ADXL, 120, 100, 1), 15));
        DspError e = assertThrows(DspError.class,
            () -> VibFeatures.buildConfig("ADXL", VibFeatures.ARCH_HOKO, statSettings(), List.of(new VibFeatures.Measurement("ADXL", rows)), null));
        assertTrue(e.getMessage().contains("512"), e.getMessage());

        Map<String, Object> cfg = VibFeatures.buildConfig("ADXL", VibFeatures.ARCH_HOKO, statSettings(), List.of(adxlSet(120, 256, 5, 15)), null);
        DspError fs = assertThrows(DspError.class, () -> VibFeatures.features(adxlSet(120, 256, 6, 14), cfg)); // 0x0E = 1600Hz
        assertTrue(fs.getMessage().contains("Fs"), fs.getMessage());
        // 학습 Fs가 섞이면 학습 거부
        assertThrows(DspError.class, () -> VibFeatures.buildConfig("ADXL", VibFeatures.ARCH_HOKO, statSettings(),
            List.of(adxlSet(120, 256, 7, 15), adxlSet(120, 256, 8, 14)), null));
    }

    @Test
    void piezoHokoScaleMatchesStatFormula() {
        Map<String, Object> s = statSettings();
        assertEquals(1000.0 * 3.89 / 4096.0 / 100.0, VibFeatures.gPerCount("PIEZO", s), 1e-12);
    }

    static int argmax(List<Double> v) {
        int best = 0;
        for (int i = 1; i < v.size(); i++) if (v.get(i) > v.get(best)) best = i;
        return best;
    }

    @SuppressWarnings("unused")
    private static List<Double> list(double... v) {
        List<Double> out = new ArrayList<>();
        for (double x : v) out.add(x);
        return out;
    }
}
