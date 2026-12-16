package com.sensorplatform.dsp;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;

/**
 * 그래프 응답 경량화: 피크 보존 min-max 엔벨로프 다운샘플링 + 유효숫자 반올림 (compute {@code app/view_pack.py} 이식).
 */
public final class ViewPack {

    private ViewPack() {}

    public static final int DEFAULT_LIMIT = 16384;

    /** X/Y 패킹 결과. */
    public record Pair(List<Double> x, List<Double> y) {}

    /** NaN/Inf → 0. */
    static double[] clean(double[] values) {
        double[] out = new double[values.length];
        for (int i = 0; i < values.length; i++) out[i] = Double.isFinite(values[i]) ? values[i] : 0.0;
        return out;
    }

    /** Y 값: 소수 최소 6자리·유효숫자 6자리 수준 반올림. */
    public static double roundY(double v) {
        if (v == 0.0) return 0.0;
        int digits = Math.max(6, 6 - (int) Math.floor(Math.log10(Math.abs(v))));
        return Py.round(v, digits);
    }

    /** X 값: 유효숫자 12자리. */
    public static double roundX(double v) {
        if (!Double.isFinite(v) || v == 0.0) return v == 0.0 ? 0.0 : v;
        return new BigDecimal(v).round(new MathContext(12, RoundingMode.HALF_EVEN)).doubleValue();
    }

    /** 피크(최소·최대)를 보존하며 최대 {@code limit}개로 줄일 인덱스. */
    public static int[] envelopeIndex(double[] values, int limit) {
        double[] data = clean(values);
        int count = data.length;
        if (count <= limit) {
            int[] all = new int[count];
            for (int i = 0; i < count; i++) all[i] = i;
            return all;
        }
        int buckets = Math.max(1, limit / 2);
        double step = (double) count / buckets;
        int[] edges = new int[buckets + 1];
        for (int i = 0; i < buckets; i++) edges[i] = (int) (i * step);
        edges[buckets] = count;
        int[] chosen = new int[2 * buckets];
        int c = 0;
        for (int b = 0; b < buckets; b++) {
            int start = edges[b];
            int stop = edges[b + 1];
            if (stop <= start) continue;
            int low = Np.argmin(data, start, stop);
            int high = Np.argmax(data, start, stop);
            if (low > high) {
                int t = low;
                low = high;
                high = t;
            }
            chosen[c++] = low;
            if (high != low) chosen[c++] = high;
        }
        int[] out = new int[c];
        System.arraycopy(chosen, 0, out, 0, c);
        return out;
    }

    public static int[] envelopeIndex(double[] values) {
        return envelopeIndex(values, DEFAULT_LIMIT);
    }

    /** 지정 인덱스 값 (반올림 적용). */
    public static List<Double> take(double[] values, int[] index, boolean xAxis) {
        double[] data = clean(values);
        List<Double> out = new ArrayList<>(index.length);
        if (data.length == 0) return out;
        for (int i : index) out.add(xAxis ? roundX(data[i]) : roundY(data[i]));
        return out;
    }

    /** (X, Y) 쌍에 Y 기준 엔벨로프 다운샘플링 + 반올림. */
    public static Pair packPair(double[] xValues, double[] yValues) {
        double[] y = clean(yValues);
        double[] x = clean(xValues);
        int count = Math.min(x.length, y.length);
        if (count == 0) return new Pair(new ArrayList<>(), new ArrayList<>());
        double[] yc = java.util.Arrays.copyOf(y, count);
        double[] xc = java.util.Arrays.copyOf(x, count);
        int[] index = envelopeIndex(yc);
        return new Pair(take(xc, index, true), take(yc, index, false));
    }
}
