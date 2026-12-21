package com.sensorplatform.stats.support;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sensorplatform.common.error.ApiException;
import com.sensorplatform.common.support.Values;
import com.sensorplatform.stats.service.StatsService;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

/** web_ultrasonic ultra_stats.py · compute-ai limits.py와 같은 값이 나오는지 확인. */
class StatsMathTest {

    private static final double EPS = 1e-9;

    @Test
    void leqMergeIsEnergyAverageWeightedByCount() {
        // 같은 값끼리는 그대로
        assertEquals(60.0, UltraStatMath.leqMerge(60.0, 3, 60.0, 7), EPS);
        // 60 dB 1건 + 70 dB 1건 = 10·log10((10^6 + 10^7)/2) = 67.403626...
        double expected = 10 * Math.log10((Math.pow(10, 6) + Math.pow(10, 7)) / 2);
        assertEquals(expected, UltraStatMath.leqMerge(60.0, 1, 70.0, 1), 1e-9);
        // 큰 값(넘침 방지)도 계산된다
        assertEquals(500.0, UltraStatMath.leqMerge(500.0, 1, 500.0, 1), 1e-9);
        // null은 다른 쪽 값
        assertEquals(55.0, UltraStatMath.leqMerge(null, 0, 55.0, 4));
        assertNull(UltraStatMath.leqMerge(null, 0, null, 0));
    }

    @Test
    void histLevelsMatchPythonDefinition() {
        // 칸 100(50.0dB) 9건, 칸 120(60.0dB) 1건
        TreeMap<Integer, Long> h = UltraStatMath.histLoad(Map.of("100", 9, "120", 1));
        // L10: 상위 10% 이상 레벨 → 누적 >= 9 에 도달하는 칸 = 100 → 50.0
        assertEquals(50.0, UltraStatMath.histLevel(h, 0.10), EPS);
        // L90: 누적 >= 1 → 칸 100 → 50.0
        assertEquals(50.0, UltraStatMath.histLevel(h, 0.90), EPS);
        TreeMap<Integer, Long> h2 = UltraStatMath.histLoad(Map.of("100", 1, "120", 9));
        assertEquals(60.0, UltraStatMath.histLevel(h2, 0.10), EPS);
        assertEquals(50.0, UltraStatMath.histLevel(h2, 0.90), EPS);
        assertNull(UltraStatMath.histLevel(new TreeMap<>(), 0.1));
    }

    @Test
    void mergeRowsKeepsMaxPeakFrequencyAndSumsHist() {
        UltraStatMath.Row a = row(10, 60.0, 70.0, 40.0, Map.of("120", 10));
        UltraStatMath.Row b = row(30, 66.0, 75.0, 45.0, Map.of("132", 30));
        UltraStatMath.Row m = UltraStatMath.mergeAll(List.of(a, b));
        assertEquals(40, m.packetCount);
        assertEquals(75.0, m.peakDbMax, EPS);
        assertEquals(45.0, m.peakKhz, EPS); // 최대 피크를 낸 줄의 주파수
        assertEquals(40L, m.peakHist.values().stream().mapToLong(Long::longValue).sum());
        assertEquals((10 * 3.0 + 30 * 5.0) / 40, m.prominenceDb, EPS);
        double leq = 10 * Math.log10((10 * Math.pow(10, 6.0) + 30 * Math.pow(10, 6.6)) / 40);
        assertEquals(leq, m.leq.get("peak_db"), 1e-9);
        // 원본은 바뀌지 않는다
        assertEquals(10, a.packetCount);
    }

    @Test
    void zoneBoundsFollowIso20816DefaultsAndCustomOrder() {
        Map<String, Object> def = StatsService.zoneBounds(null, null, null);
        assertEquals(4.5, (double) def.get("limit"), EPS);
        assertEquals(1.4, (double) def.get("good"), EPS);
        assertEquals(2.8, (double) def.get("caution"), EPS);
        assertFalse((boolean) def.get("custom"));
        Map<String, Object> custom = StatsService.zoneBounds(7.1, 2.3, 4.5);
        assertTrue((boolean) custom.get("custom"));
        // 순서가 틀리면 사용자 값을 버리고 비율로 계산(compute-ai와 동일)
        Map<String, Object> bad = StatsService.zoneBounds(7.1, 4.5, 2.3);
        assertFalse((boolean) bad.get("custom"));
        assertEquals(7.1 * 1.4 / 4.5, (double) bad.get("good"), EPS);
    }

    @Test
    void baselineSettingIsClamped() {
        Map<String, Object> raw = new HashMap<>();
        raw.put("days", 500);
        raw.put("starts", Map.of("aa:bb", "2026-12-01T10:37:00", "", "2026-12-01T00:00:00", "CC", "not-a-date"));
        Map<String, Object> clean = StatsService.cleanBaseline(raw);
        assertEquals(90, clean.get("days"));
        assertEquals(Map.of("AA:BB", "2026-12-01T10:00:00"), clean.get("starts"));
        assertEquals(7, StatsService.cleanBaseline(null).get("days"));
    }

    @Test
    void kindViewAcceptsBooleansAndLegacyNumbers() {
        assertNull(StatsService.kindView(Map.of()));
        Map<String, Boolean> v = StatsService.kindView(Map.of("PIEZO", true, "ADXL", false, "ULTRASONIC", -1));
        assertTrue(StatsService.isShown(v, "PIEZO"));
        assertFalse(StatsService.isShown(v, "ADXL"));
        assertFalse(StatsService.isShown(v, "ULTRASONIC"));
        Map<String, Boolean> legacy = StatsService.kindView(Map.of("MEMS", 1));
        assertTrue(StatsService.isShown(legacy, "ADXL"));
        assertTrue(StatsService.isShown(legacy, "PIEZO")); // 받은 적 없는 종류는 보임
    }

    @Test
    void periodStartsAlignToHourOrDay() {
        LocalDateTime now = LocalDateTime.of(2026, 12, 15, 14, 37, 12);
        assertEquals(LocalDateTime.of(2026, 12, 14, 15, 0), StatsService.period("24h", "", now).start());
        assertEquals("hour", StatsService.period("24h", "", now).bucket());
        assertEquals(LocalDateTime.of(2026, 12, 9, 0, 0), StatsService.period("7d", "", now).start());
        assertEquals("day", StatsService.period("7d", "", now).bucket());
        assertEquals("hour", StatsService.period("30d", "hour", now).bucket());
        assertNull(StatsService.period("all", "", now).start());
        assertEquals("24h", StatsService.period("bogus", "", now).key());
    }

    @Test
    void profileSummaryMatchesPythonFormat() {
        Map<String, Object> s = Map.of(
            "filters", Map.of(
                "hpf", Map.of("on", true, "hz", 10.0, "order", 4),
                "lpf", Map.of("on", true, "hz", 1000.0, "order", 4),
                "notch", Map.of("on", false, "hz", 975.0, "width", 20.0)),
            "correction", Map.of("frequency_enabled", true, "sensitivity_enabled", true),
            "g_per_lsb", 0.00390625,
            "piezo", Map.of("vmax", 3.89, "amax", 4096.0, "sensitivity", 100.0),
            "window", Map.of("name", "Blackman", "beta", 8.6),
            "psd", Map.of("segment", "전체", "overlap", 50.0, "target", 30));
        assertEquals(
            "HPF 10Hz · LPF 1000Hz · 보정 주파수·감도 · g/LSB 0.00390625 · PIEZO 3.89V/4096·100mV/g · Blackman · N=전체",
            StatProfileSummary.summary(s));
        assertEquals("(읽을 수 없는 기준)", StatProfileSummary.summary(Map.of("filters", "x")));
    }

    @Test
    void dateParamAndMacValidation() {
        assertEquals("2026-12-01 00:00:00.000", Values.dateParam("2026-12-01", false, "start"));
        assertEquals("2026-12-01 23:59:59.999", Values.dateParam("2026-12-01", true, "end"));
        assertEquals("2026-12-01 10:30:59.999", Values.dateParam("2026-12-01T10:30", true, "end"));
        assertNull(Values.dateParam("", false, "start"));
        assertThrows(ApiException.class, () -> Values.dateParam("2026/12/01", false, "start"));
        assertEquals("AABBCCDDEEFF", Values.requireMac(" aabbccddeeff "));
        assertThrows(ApiException.class, () -> Values.requireMac("AA BB"));
        assertThrows(ApiException.class, () -> Values.requireMac("X".repeat(33)));
        assertThrows(ApiException.class, () -> Values.checkPassword("한글비밀번호가스물다섯자가넘으면칠십이바이트를넘습니다", "pw"));
    }

    private static UltraStatMath.Row row(long n, double peakLeq, double peakMax, double khz, Map<String, Object> hist) {
        UltraStatMath.Row r = new UltraStatMath.Row();
        r.packetCount = n;
        for (String k : UltraStatMath.LEQ_KEYS) r.leq.put(k, peakLeq);
        r.peakDbMax = peakMax;
        r.overallDbMax = peakMax;
        r.peakKhz = khz;
        r.prominenceDb = n == 10 ? 3.0 : 5.0;
        r.peakHist = UltraStatMath.histLoad(hist);
        return r;
    }
}
