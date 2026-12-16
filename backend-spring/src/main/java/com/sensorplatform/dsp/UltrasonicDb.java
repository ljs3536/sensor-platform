package com.sensorplatform.dsp;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 초음파 스펙트럼 크기(M) → 추정 dB SPL 환산 (compute {@code app/ultrasonic_db.py} 이식).
 * <p>
 * {@code dB SPL = 20·log10(M) + offset_db + 주파수별 직선 보간 보정(dB)}.
 */
public final class UltrasonicDb {

    private UltrasonicDb() {}

    public static final String SETTING_KEY = "ultrasonic_db";
    public static final double DEFAULT_OFFSET_DB = 63.4;
    private static final double[][] DEFAULT_CORRECTIONS = {
        {25.0, 15.8}, {30.0, 13.8}, {35.0, 9.3}, {40.0, 5.8}, {45.0, 0.0},
        {50.0, 4.8}, {55.0, 10.8}, {59.0, 14.3}, {62.0, 11.8}, {65.0, 12.8},
        {70.0, 14.3}, {75.0, 15.8}, {80.0, 16.8}};
    public static final int MAX_CORRECTION_POINTS = 200;
    public static final String UNIT_LABEL = "추정 dB SPL";

    /** 계산용 설정 (오프셋, kHz 오름차순 보정점). */
    public record Config(double offsetDb, double[] khz, double[] db) {

        /** 저장·응답용 형태 {@code {"offset_db", "corrections": [[khz, db], ...]}}. */
        public Map<String, Object> toMap() {
            List<List<Double>> pts = new ArrayList<>();
            for (int i = 0; i < khz.length; i++) pts.add(List.of(khz[i], db[i]));
            Map<String, Object> m = new java.util.LinkedHashMap<>();
            m.put("offset_db", offsetDb);
            m.put("corrections", pts);
            return m;
        }
    }

    public static Config defaultConfig() {
        double[] k = new double[DEFAULT_CORRECTIONS.length];
        double[] d = new double[DEFAULT_CORRECTIONS.length];
        for (int i = 0; i < k.length; i++) {
            k[i] = DEFAULT_CORRECTIONS[i][0];
            d[i] = DEFAULT_CORRECTIONS[i][1];
        }
        return new Config(DEFAULT_OFFSET_DB, k, d);
    }

    /** 설정 검증·정규화 ({@code clean_config}). */
    public static Config clean(Object value) {
        Map<?, ?> v = value instanceof Map<?, ?> m ? m : Map.of();
        double offset;
        try {
            Object raw = v.containsKey("offset_db") ? v.get("offset_db") : DEFAULT_OFFSET_DB;
            offset = Py.toFloat(raw);
        } catch (DspError ex) {
            throw new DspError("기준 상수(dB)는 숫자여야 합니다");
        }
        if (!Double.isFinite(offset) || Math.abs(offset) > 300) throw new DspError("기준 상수(dB)는 -300~300 사이 숫자여야 합니다");
        Object rawPoints = v.get("corrections");
        List<?> list = Py.truthy(rawPoints) && rawPoints instanceof List<?> l ? l : List.of();
        if (list.size() > MAX_CORRECTION_POINTS) throw new DspError("주파수 보정 점은 " + MAX_CORRECTION_POINTS + "개까지입니다");
        TreeMap<Double, Double> points = new TreeMap<>();
        int index = 0;
        for (Object item : list) {
            index++;
            double khz;
            double db;
            try {
                if (item instanceof Map<?, ?> im) {
                    khz = Py.toFloat(im.get("khz"));
                    db = Py.toFloat(im.get("db"));
                } else if (item instanceof List<?> il) {
                    if (il.size() < 2) throw new DspError("index");
                    khz = Py.toFloat(il.get(0));
                    db = Py.toFloat(il.get(1));
                } else if (item instanceof String s) {
                    if (s.length() < 2) throw new DspError("index");
                    khz = Py.toFloat(s.substring(0, 1));
                    db = Py.toFloat(s.substring(1, 2));
                } else {
                    throw new DspError("type");
                }
            } catch (DspError ex) {
                throw new DspError("주파수 보정 " + index + "번째 줄: 'kHz dB' 두 숫자여야 합니다");
            }
            if (!(Double.isFinite(khz) && Double.isFinite(db)) || khz <= 0 || Math.abs(db) > 120) {
                throw new DspError("주파수 보정 " + index + "번째 줄: kHz는 0보다 크고, dB는 -120~120이어야 합니다");
            }
            points.put(Py.round(khz, 6), Py.round(db, 6));
        }
        double[] k = new double[points.size()];
        double[] d = new double[points.size()];
        int i = 0;
        for (Map.Entry<Double, Double> e : points.entrySet()) {
            k[i] = e.getKey();
            d[i] = e.getValue();
            i++;
        }
        return new Config(Py.round(offset, 6), k, d);
    }

    /** 보정 테이블 직선 보간 ({@code np.interp}, 범위 밖은 끝점 값). */
    public static double[] correctionDb(double[] freqKhz, Config cfg) {
        double[] out = new double[freqKhz.length];
        if (cfg.khz().length == 0) return out;
        for (int i = 0; i < freqKhz.length; i++) out[i] = interp(freqKhz[i], cfg.khz(), cfg.db());
        return out;
    }

    /** NumPy {@code np.interp} 단일 값. */
    static double interp(double x, double[] xp, double[] fp) {
        int n = xp.length;
        if (Double.isNaN(x)) return x;
        if (n == 1) return fp[0];
        if (x < xp[0]) return fp[0];
        if (x > xp[n - 1]) return fp[n - 1];
        if (x == xp[n - 1]) return fp[n - 1];
        int lo = 0;
        int hi = n - 1;
        while (hi - lo > 1) {
            int mid = (lo + hi) >>> 1;
            if (xp[mid] <= x) lo = mid;
            else hi = mid;
        }
        int j = lo;
        double slope = (fp[j + 1] - fp[j]) / (xp[j + 1] - xp[j]);
        double r = slope * (x - xp[j]) + fp[j];
        if (Double.isNaN(r)) {
            r = slope * (x - xp[j + 1]) + fp[j + 1];
            if (Double.isNaN(r) && fp[j] == fp[j + 1]) r = fp[j];
        }
        return r;
    }

    /** 추정 dB SPL (M ≤ 0 빈은 NaN). */
    public static double[] toDbSpl(double[] freqKhz, double[] magnitude, Config cfg) {
        Config c = cfg == null ? defaultConfig() : cfg;
        double[] corr = correctionDb(freqKhz, c);
        double[] out = new double[magnitude.length];
        for (int i = 0; i < magnitude.length; i++) {
            double level = magnitude[i] > 0 ? 20.0 * Math.log10(magnitude[i]) : Double.NaN;
            out[i] = level + c.offsetDb() + corr[i];
        }
        return out;
    }

    /** 화면 표시용 환산 공식 한 줄. */
    public static String describe(Config cfg) {
        int count = cfg.khz().length;
        String corr = count > 0 ? " + 주파수 보정(" + count + "점, 직선 보간)" : "";
        return UNIT_LABEL + " = 20·log10(M) + " + Py.g(cfg.offsetDb()) + corr + " · 45 kHz·NM·Hann 기준 추정값(실측 교정 전)";
    }
}
