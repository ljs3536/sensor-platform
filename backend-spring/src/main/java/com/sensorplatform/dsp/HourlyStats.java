package com.sensorplatform.dsp;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 매시간 통계 버킷 계산 (compute {@code workers/stats_worker.py} 의 순수 계산부 이식).
 * DB 조회·UPSERT·커서는 Spring {@code StatsScheduler} 가 맡고, 여기서는 행 목록 → 집계 1행만 만든다.
 */
public final class HourlyStats {

    private HourlyStats() {}

    public static final int ULTRA_STAT_VERSION = 2;
    public static final double HIST_STEP_DB = 0.5;
    public static final String ULTRA_CURSOR_KEY = "ultra_stat:all";
    public static final String VIBE_CURSOR_KEY = "vibe_stat:all";

    /** 통계 스키마 버전 + dB 보정 설정의 SHA-1 앞 16자 (설정 변경 감지). */
    public static String ultraConfigHash(UltrasonicDb.Config cfg) {
        Map<String, Object> wrap = new LinkedHashMap<>();
        wrap.put("v", ULTRA_STAT_VERSION);
        wrap.put("db", cfg.toMap());
        byte[] raw = PyJson.compact(wrap, true).getBytes(StandardCharsets.UTF_8);
        try {
            byte[] digest = MessageDigest.getInstance("SHA-1").digest(raw);
            return HexFormat.of().formatHex(digest).substring(0, 16);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    /** 대역 dB 에너지 합성 10·log10(Σ10^(L/10)) (log-sum-exp). */
    static Double bandDb(double[] values) {
        double[] finite = Np.finite(values);
        if (finite.length == 0) return null;
        double top = Np.max(finite);
        double[] p = new double[finite.length];
        for (int i = 0; i < finite.length; i++) p[i] = Math.pow(10.0, (finite[i] - top) / 10.0);
        double total = Np.sum(p);
        if (total <= 0 || !Double.isFinite(total)) return null;
        return top + 10.0 * Math.log10(total);
    }

    /** 패킷별 dB 목록의 Leq = 10·log10(mean(10^(L/10))). */
    static Double leqList(List<Double> values) {
        List<Double> valid = new ArrayList<>();
        for (Double v : values) if (v != null && Double.isFinite(v)) valid.add(v);
        if (valid.isEmpty()) return null;
        double[] arr = valid.stream().mapToDouble(Double::doubleValue).toArray();
        double top = Np.max(arr);
        double[] p = new double[arr.length];
        for (int i = 0; i < arr.length; i++) p[i] = Math.pow(10.0, (arr[i] - top) / 10.0);
        double meanPow = Np.mean(p);
        if (meanPow <= 0 || !Double.isFinite(meanPow)) return null;
        return top + 10.0 * Math.log10(meanPow);
    }

    private static double[] select(double[] level, double[] freq, double lo, double hi) {
        List<Double> out = new ArrayList<>();
        for (int i = 0; i < level.length; i++) if (freq[i] >= lo && freq[i] < hi) out.add(level[i]);
        return out.stream().mapToDouble(Double::doubleValue).toArray();
    }

    /** 초음파 패킷 1건 지표 (디코드 실패·유효 dB 없음 → null). */
    public static Map<String, Object> ultrasonicPacketMetrics(Object sensorDataHex, UltrasonicDb.Config cfg) {
        Decode.Ultra u;
        try {
            u = Decode.decodeUltrasonicHex(sensorDataHex);
        } catch (RuntimeException ex) {
            return null;
        }
        double[] amp = u.amp();
        double[] freq = u.freqKhz();
        double[] level = UltrasonicDb.toDbSpl(freq, amp, cfg);
        double offset = cfg.offsetDb();
        // 노이즈 플로어·돌출도는 주파수 보정 전 원시 dB 기준
        double[] raw = new double[amp.length];
        for (int i = 0; i < amp.length; i++) raw[i] = (amp[i] > 0 ? 20.0 * Math.log10(amp[i]) : Double.NaN) + offset;
        Double overall = bandDb(level);
        boolean any = false;
        double[] safe = new double[level.length];
        for (int i = 0; i < level.length; i++) {
            boolean fin = Double.isFinite(level[i]);
            any |= fin;
            safe[i] = fin ? level[i] : Double.NEGATIVE_INFINITY;
        }
        if (overall == null || !any) return null;
        int peakIdx = Np.argmax(safe, 0);
        double peakDb = level[peakIdx];
        double peakKhz = freq[peakIdx];
        double[] rawFinite = Np.finite(raw);
        Double floorDb = rawFinite.length > 0 ? Np.median(rawFinite) : null;
        Double prominence = floorDb != null && Double.isFinite(raw[peakIdx]) ? raw[peakIdx] - floorDb : null;
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("overall_db", overall);
        m.put("peak_db", peakDb);
        m.put("peak_khz", peakKhz);
        m.put("floor_db", floorDb);
        m.put("prominence_db", prominence);
        m.put("hist_bin", (long) Math.rint(peakDb / HIST_STEP_DB));
        m.put("band_low_db", bandDb(select(level, freq, 25.0, 35.0)));
        m.put("band_mid_db", bandDb(select(level, freq, 35.0, 50.0)));
        m.put("band_high_db", bandDb(select(level, freq, 50.0, Double.POSITIVE_INFINITY)));
        return m;
    }

    private static Double d(Map<String, Object> m, String key) {
        Object v = m.get(key);
        return v == null ? null : ((Number) v).doubleValue();
    }

    private static List<Double> col(List<Map<String, Object>> ms, String key) {
        List<Double> out = new ArrayList<>();
        for (Map<String, Object> m : ms) out.add(d(m, key));
        return out;
    }

    /** (mac, hour) 의 전체 초음파 패킷 → ultra_stat 1행 (유효 패킷 없으면 null). */
    public static Map<String, Object> aggregateUltrasonicHour(String mac, String hour, List<Map<String, Object>> rows,
                                                              UltrasonicDb.Config cfg) {
        List<Map<String, Object>> okRows = new ArrayList<>();
        List<Map<String, Object>> ms = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            Map<String, Object> m = ultrasonicPacketMetrics(row.get("sensor_data_hex"), cfg);
            if (m != null) {
                okRows.add(row);
                ms.add(m);
            }
        }
        if (ms.isEmpty()) return null;
        TreeMap<Long, Integer> hist = new TreeMap<>();
        double maxPeak = Double.NEGATIVE_INFINITY;
        double maxPeakKhz = 0.0;
        for (Map<String, Object> m : ms) {
            hist.merge((Long) m.get("hist_bin"), 1, Integer::sum);
            double pk = d(m, "peak_db");
            if (pk >= maxPeak) {
                maxPeak = pk;
                maxPeakKhz = d(m, "peak_khz");
            }
        }
        List<Double> prom = new ArrayList<>();
        for (Map<String, Object> m : ms) if (m.get("prominence_db") != null) prom.add(d(m, "prominence_db"));
        List<String> times = new ArrayList<>();
        List<Long> ids = new ArrayList<>();
        for (Map<String, Object> r : okRows) {
            times.add(PyTime.dtMs(r.get("received_at")));
            ids.add(((Number) r.get("id")).longValue());
        }
        Map<String, Object> histJson = new LinkedHashMap<>();
        for (Map.Entry<Long, Integer> e : hist.entrySet()) histJson.put(String.valueOf(e.getKey()), e.getValue());
        double overallMax = Double.NEGATIVE_INFINITY;
        for (Map<String, Object> m : ms) overallMax = Math.max(overallMax, d(m, "overall_db"));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("mac", mac);
        out.put("hour", hour);
        out.put("packet_count", ms.size());
        out.put("overall_db", leqList(col(ms, "overall_db")));
        out.put("overall_db_max", overallMax);
        out.put("peak_db", leqList(col(ms, "peak_db")));
        out.put("peak_db_max", maxPeak);
        out.put("peak_khz", maxPeakKhz);
        out.put("band_low_db", leqList(col(ms, "band_low_db")));
        out.put("band_mid_db", leqList(col(ms, "band_mid_db")));
        out.put("band_high_db", leqList(col(ms, "band_high_db")));
        out.put("floor_db", leqList(col(ms, "floor_db")));
        out.put("prominence_db", prom.isEmpty() ? null : Np.mean(prom.stream().mapToDouble(Double::doubleValue).toArray()));
        out.put("peak_hist", PyJson.compact(histJson, false));
        out.put("first_at", Collections.min(times));
        out.put("last_at", Collections.max(times));
        out.put("first_id", Collections.min(ids));
        out.put("through_id", Collections.max(ids));
        return out;
    }

    private record Item(Map<String, Object> st, String when, long lo, long hi) {}

    /** (mac, sensor_type, hour) 의 전체 진동 패킷 → measurement 1행 (유효 세트 없으면 null). */
    public static Map<String, Object> aggregateVibrationHour(long profileId, String mac, String sensorType, String hour,
                                                             List<Map<String, Object>> rows, Map<String, Object> profileSettings) {
        List<Item> items = new ArrayList<>();
        Comparator<Map<String, Object>> byId = Comparator.comparingLong(r -> ((Number) r.get("id")).longValue());
        if ("ADXL".equals(sensorType)) {
            Map<String, List<Map<String, Object>>> bySource = new LinkedHashMap<>();
            for (Map<String, Object> r : rows) {
                Object src = r.get("source");
                bySource.computeIfAbsent(Py.truthy(src) ? Py.str(src) : "", k -> new ArrayList<>()).add(r);
            }
            for (List<Map<String, Object>> srcRows : bySource.values()) {
                srcRows.sort(byId);
                for (Map<String, Map<String, Object>> found : Decode.groupAdxlCompleteSets(srcRows)) {
                    Map<String, Object> st;
                    try {
                        st = VibrationEngine.computeAdxlSetStats(found, profileSettings);
                    } catch (RuntimeException ex) {
                        continue;
                    }
                    String when = null;
                    long lo = Long.MAX_VALUE;
                    long hi = Long.MIN_VALUE;
                    for (String a : List.of("X", "Y", "Z")) {
                        String t = PyTime.dtMs(found.get(a).get("received_at"));
                        if (when == null || t.compareTo(when) > 0) when = t;
                        long id = ((Number) found.get(a).get("id")).longValue();
                        lo = Math.min(lo, id);
                        hi = Math.max(hi, id);
                    }
                    items.add(new Item(st, when, lo, hi));
                }
            }
        } else {
            List<Map<String, Object>> sorted = new ArrayList<>(rows);
            sorted.sort(byId);
            for (Map<String, Object> r : sorted) {
                Map<String, Object> st;
                try {
                    st = VibrationEngine.computePiezoPacketStats(r, profileSettings);
                } catch (RuntimeException ex) {
                    continue;
                }
                long pid = ((Number) r.get("id")).longValue();
                items.add(new Item(st, PyTime.dtMs(r.get("received_at")), pid, pid));
            }
        }
        if (items.isEmpty()) return null;
        List<Map<String, Object>> stats = items.stream().map(Item::st).toList();
        List<String> times = items.stream().map(Item::when).toList();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("profile_id", profileId);
        out.put("mac", mac);
        out.put("sensor_type", sensorType);
        out.put("hour", hour);
        out.put("srss_mms", mean(stats, "srss_mms"));
        out.put("srss_mms_max", maxOf(stats, "srss_mms"));
        out.put("x_mms", mean(stats, "x_mms"));
        out.put("y_mms", mean(stats, "y_mms"));
        out.put("z_mms", mean(stats, "z_mms"));
        out.put("srss", mean(stats, "srss"));
        out.put("rms", mean(stats, "rms"));
        out.put("peak", maxOf(stats, "peak"));
        out.put("set_count", stats.size());
        out.put("first_at", Collections.min(times));
        out.put("last_at", Collections.max(times));
        out.put("received_at", Collections.max(times));
        out.put("first_id", items.stream().mapToLong(Item::lo).min().getAsLong());
        out.put("through_id", items.stream().mapToLong(Item::hi).max().getAsLong());
        out.put("g_per_lsb", stats.get(stats.size() - 1).get("g_per_lsb"));
        out.put("sample_rate", single(stats, "sample_rate"));
        out.put("sample_count", single(stats, "sample_count"));
        return out;
    }

    private static Double mean(List<Map<String, Object>> stats, String key) {
        List<Double> vals = new ArrayList<>();
        for (Map<String, Object> s : stats) if (s.get(key) != null) vals.add(d(s, key));
        return vals.isEmpty() ? null : Np.mean(vals.stream().mapToDouble(Double::doubleValue).toArray());
    }

    private static double maxOf(List<Map<String, Object>> stats, String key) {
        double best = Double.NEGATIVE_INFINITY;
        boolean first = true;
        for (Map<String, Object> s : stats) {
            double v = d(s, key);
            if (first || v > best) best = v;
            first = false;
        }
        return best;
    }

    /** 집합 원소가 하나(수치 동일)면 그 값, 아니면 null. */
    private static Object single(List<Map<String, Object>> stats, String key) {
        Map<Object, Object> seen = new HashMap<>();
        Object firstVal = null;
        for (Map<String, Object> s : stats) {
            Object v = s.get(key);
            Object k = v instanceof Number n ? (Object) n.doubleValue() : v;
            if (seen.isEmpty()) firstVal = v;
            seen.putIfAbsent(k, v);
        }
        return seen.size() == 1 ? firstVal : null;
    }
}
