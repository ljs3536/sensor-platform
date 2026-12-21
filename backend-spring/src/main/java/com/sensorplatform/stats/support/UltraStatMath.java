package com.sensorplatform.stats.support;

import com.sensorplatform.common.support.Values;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 초음파 시간 통계(ultra_stat) 묶기 계산 — web_ultrasonic/src/ultra_stats.py 이식(STAT_VERSION 2).
 *
 * - dB 지표(피크·바닥·합산·대역)는 Leq = 10·log10(패킷 수 가중 평균 10^(dB/10))로 합친다.
 * - 피크 돌출 dB는 차이 값이라 산술 가중 평균.
 * - L10·L90은 피크 dB 0.5 dB 칸 히스토그램(peak_hist)을 칸끼리 더해 계산한다(어느 묶음 단위로도 정확).
 * - ΔdB는 저장하지 않고 조회 때 기준 기간 값과의 차이로 계산한다.
 */
public final class UltraStatMath {

    /** 히스토그램 계급 간격(0.5 dB). */
    public static final double HIST_STEP_DB = 0.5;
    /** 에너지 가중 평균(Leq) 합산 대상 dB 지표 컬럼 키 목록. */
    public static final String[] LEQ_KEYS = {"overall_db", "peak_db", "floor_db", "band_low_db", "band_mid_db", "band_high_db"};

    private UltraStatMath() {}

    /**
     * 두 Leq 값을 패킷 수 가중 에너지 평균으로 합친다.
     * <p>
     * 로그-합-지수(log-sum-exp) 트릭으로 {@code top = max(v1, v2)}를 빼 오버플로/언더플로를 방지한다.
     *
     * @param v1 첫 번째 구간 Leq(dB)
     * @param n1 첫 번째 구간 패킷 수
     * @param v2 두 번째 구간 Leq(dB)
     * @param n2 두 번째 구간 패킷 수
     * @return 합산된 Leq(dB)
     */
    public static Double leqMerge(Double v1, long n1, Double v2, long n2) {
        if (v1 == null) return v2;
        if (v2 == null) return v1;
        if (n1 + n2 <= 0) return null;
        double top = Math.max(v1, v2);
        double power = (n1 * Math.pow(10.0, (v1 - top) / 10.0) + n2 * Math.pow(10.0, (v2 - top) / 10.0)) / (n1 + n2);
        return top + 10.0 * Math.log10(power);
    }

    /** 피크 돌출도(prominence_db) 등 차이 지표에 사용하는 패킷 수 기반 산술 가중 평균을 계산한다. */
    public static Double weightedAvg(Double v1, long n1, Double v2, long n2) {
        if (v1 == null) return v2;
        if (v2 == null) return v1;
        if (n1 + n2 <= 0) return null;
        return (v1 * n1 + v2 * n2) / (n1 + n2);
    }

    /** 저장된 히스토그램({"칸번호": 개수}) → 정렬 맵. 칸 번호 k의 값 = k × 0.5 dB. */
    public static TreeMap<Integer, Long> histLoad(Object raw) {
        TreeMap<Integer, Long> out = new TreeMap<>();
        Map<String, Object> m = Values.asMap(raw);
        if (m == null) return out;
        for (Map.Entry<String, Object> e : m.entrySet()) {
            try {
                int k = Integer.parseInt(e.getKey().trim());
                long v = Values.toLongOr(e.getValue(), 0);
                if (v > 0) out.merge(k, v, Long::sum);
            } catch (NumberFormatException ignored) {
            }
        }
        return out;
    }

    /** 두 피크 dB 히스토그램의 동일 계급(bin) 빈도를 합산하여 새 정렬 맵을 반환한다. */
    public static TreeMap<Integer, Long> histMerge(TreeMap<Integer, Long> a, TreeMap<Integer, Long> b) {
        TreeMap<Integer, Long> out = new TreeMap<>(a);
        b.forEach((k, v) -> out.merge(k, v, Long::sum));
        return out;
    }

    /** L_x: 그 값 이상이 전체의 exceedRatio 비율이 되는 레벨. L10 → 0.10, L90 → 0.90. */
    public static Double histLevel(TreeMap<Integer, Long> hist, double exceedRatio) {
        long total = 0;
        for (long v : hist.values()) total += v;
        if (total <= 0) return null;
        double need = (1.0 - exceedRatio) * total;
        long cum = 0;
        for (Map.Entry<Integer, Long> e : hist.entrySet()) {
            cum += e.getValue();
            if (cum >= need) return e.getKey() * HIST_STEP_DB;
        }
        return hist.lastKey() * HIST_STEP_DB;
    }

    /** 묶음 줄(가변). DB 행 하나 또는 여러 행을 합친 결과. */
    public static final class Row {
        public long packetCount;
        public final Map<String, Double> leq = new LinkedHashMap<>();
        public Double overallDbMax;
        public Double peakDbMax;
        public Double peakKhz;
        public Double prominenceDb;
        public TreeMap<Integer, Long> peakHist = new TreeMap<>();
        public LocalDateTime firstAt;
        public LocalDateTime lastAt;
        public LocalDateTime hour;

        /** DB {@code ultra_stat} 조회 행과 파싱된 {@code peak_hist} 객체로부터 {@link Row}를 생성한다. */
        public static Row fromDb(Map<String, Object> r, Object parsedHist) {
            Row row = new Row();
            row.packetCount = Values.toLongOr(r.get("packet_count"), 0);
            for (String k : LEQ_KEYS) row.leq.put(k, Values.toDouble(r.get(k)));
            row.overallDbMax = Values.toDouble(r.get("overall_db_max"));
            row.peakDbMax = Values.toDouble(r.get("peak_db_max"));
            row.peakKhz = Values.toDouble(r.get("peak_khz"));
            row.prominenceDb = Values.toDouble(r.get("prominence_db"));
            row.peakHist = histLoad(parsedHist);
            row.firstAt = Values.toLdt(r.get("first_at"));
            row.lastAt = Values.toLdt(r.get("last_at"));
            row.hour = Values.toLdt(r.get("hour"));
            return row;
        }

        /** 현재 {@link Row}의 깊은 복사본을 생성한다. */
        public Row copy() {
            Row c = new Row();
            c.packetCount = packetCount;
            c.leq.putAll(leq);
            c.overallDbMax = overallDbMax;
            c.peakDbMax = peakDbMax;
            c.peakKhz = peakKhz;
            c.prominenceDb = prominenceDb;
            c.peakHist = new TreeMap<>(peakHist);
            c.firstAt = firstAt;
            c.lastAt = lastAt;
            c.hour = hour;
            return c;
        }
    }

    /** 두 줄을 패킷 수 가중으로 합친다(merge_hour_row). existing이 null이면 added 복사본. */
    public static Row merge(Row existing, Row added) {
        if (existing == null) return added.copy();
        long n1 = existing.packetCount;
        long n2 = added.packetCount;
        Row out = new Row();
        out.hour = existing.hour;
        out.packetCount = n1 + n2;
        out.overallDbMax = maxOf(existing.overallDbMax, added.overallDbMax);
        if (added.peakDbMax != null && (existing.peakDbMax == null || added.peakDbMax >= existing.peakDbMax)) {
            out.peakDbMax = added.peakDbMax;
            out.peakKhz = added.peakKhz;
        } else {
            out.peakDbMax = existing.peakDbMax;
            out.peakKhz = existing.peakKhz;
        }
        out.prominenceDb = weightedAvg(existing.prominenceDb, n1, added.prominenceDb, n2);
        out.peakHist = histMerge(existing.peakHist, added.peakHist);
        out.firstAt = minOf(existing.firstAt, added.firstAt);
        out.lastAt = maxOf(existing.lastAt, added.lastAt);
        for (String k : LEQ_KEYS) {
            out.leq.put(k, leqMerge(existing.leq.get(k), n1, added.leq.get(k), n2));
        }
        return out;
    }

    /** 여러 {@code ultra_stat} 행을 순서대로 모두 병합해 단일 요약 {@link Row}를 만든다. */
    public static Row mergeAll(List<Row> rows) {
        Row merged = null;
        for (Row r : rows) merged = merge(merged, r);
        return merged;
    }

    /** 화면용 지표(_metrics_view). */
    public static Map<String, Object> view(Row row) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("packet_count", row.packetCount);
        v.put("peak_db", round(row.leq.get("peak_db"), 2));
        v.put("peak_db_max", round(row.peakDbMax, 2));
        v.put("peak_khz", round(row.peakKhz, 1));
        v.put("peak_l10", round(histLevel(row.peakHist, 0.10), 1));
        v.put("peak_l90", round(histLevel(row.peakHist, 0.90), 1));
        v.put("floor_db", round(row.leq.get("floor_db"), 2));
        v.put("prominence_db", round(row.prominenceDb, 2));
        v.put("overall_db", round(row.leq.get("overall_db"), 2));
        v.put("overall_db_max", round(row.overallDbMax, 2));
        v.put("band_low_db", round(row.leq.get("band_low_db"), 2));
        v.put("band_mid_db", round(row.leq.get("band_mid_db"), 2));
        v.put("band_high_db", round(row.leq.get("band_high_db"), 2));
        return v;
    }

    /** 현재 측정값과 기준 기간 값의 차이(ΔdB = value - base)를 소수 둘째 자리로 반올림해 반환한다. */
    public static Double delta(Object value, Object base) {
        Double a = Values.toDouble(value);
        Double b = Values.toDouble(base);
        if (a == null || b == null) return null;
        return round(a - b, 2);
    }

    /** 유한한 실수를 지정한 소수 자릿수로 반올림한다({@code null}/NaN/무한대는 {@code null}). */
    public static Double round(Double v, int digits) {
        if (v == null || !Double.isFinite(v)) return null;
        double f = Math.pow(10, digits);
        return Math.round(v * f) / f;
    }

    /** 두 nullable {@link Double} 중 최댓값을 반환한다. */
    private static Double maxOf(Double a, Double b) {
        if (a == null) return b;
        if (b == null) return a;
        return Math.max(a, b);
    }

    /** 두 nullable {@link LocalDateTime} 중 더 이른 시각을 반환한다. */
    private static LocalDateTime minOf(LocalDateTime a, LocalDateTime b) {
        if (a == null) return b;
        if (b == null) return a;
        return a.isBefore(b) ? a : b;
    }

    /** 두 nullable {@link LocalDateTime} 중 더 늦은 시각을 반환한다. */
    private static LocalDateTime maxOf(LocalDateTime a, LocalDateTime b) {
        if (a == null) return b;
        if (b == null) return a;
        return a.isAfter(b) ? a : b;
    }
}
