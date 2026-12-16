package com.sensorplatform.dsp;

import java.util.Arrays;

/**
 * NumPy 배열 연산 중 계산 결과에 영향을 주는 것만 같은 방식으로 옮긴 도우미.
 * <p>
 * 합계는 NumPy와 같은 pairwise summation(8개 누산기, 128개 블록 분할)으로 더해
 * Python 결과와의 반올림 오차 차이를 최소화한다.
 */
public final class Np {

    private Np() {}

    private static final int PW_BLOCKSIZE = 128;

    /** {@code np.sum(a)} (pairwise). */
    public static double sum(double[] a) {
        return a.length == 0 ? 0.0 : 0.0 + pairwise(a, 0, a.length);
    }

    /** {@code np.sum(a[from:to])}. */
    public static double sum(double[] a, int from, int to) {
        return to <= from ? 0.0 : 0.0 + pairwise(a, from, to - from);
    }

    private static double pairwise(double[] a, int off, int n) {
        if (n < 8) {
            double res = 0.0;
            for (int i = 0; i < n; i++) res += a[off + i];
            return res;
        }
        if (n <= PW_BLOCKSIZE) {
            double r0 = a[off], r1 = a[off + 1], r2 = a[off + 2], r3 = a[off + 3];
            double r4 = a[off + 4], r5 = a[off + 5], r6 = a[off + 6], r7 = a[off + 7];
            int i;
            int lim = n - (n % 8);
            for (i = 8; i < lim; i += 8) {
                r0 += a[off + i];
                r1 += a[off + i + 1];
                r2 += a[off + i + 2];
                r3 += a[off + i + 3];
                r4 += a[off + i + 4];
                r5 += a[off + i + 5];
                r6 += a[off + i + 6];
                r7 += a[off + i + 7];
            }
            double res = ((r0 + r1) + (r2 + r3)) + ((r4 + r5) + (r6 + r7));
            for (; i < n; i++) res += a[off + i];
            return res;
        }
        int n2 = n / 2;
        n2 -= n2 % 8;
        return pairwise(a, off, n2) + pairwise(a, off + n2, n - n2);
    }

    /** {@code np.mean(a)}. 빈 배열은 NaN. */
    public static double mean(double[] a) {
        return a.length == 0 ? Double.NaN : sum(a) / a.length;
    }

    /** {@code np.std(a)} (ddof=0). */
    public static double std(double[] a) {
        if (a.length == 0) return Double.NaN;
        double m = mean(a);
        double[] d = new double[a.length];
        for (int i = 0; i < a.length; i++) {
            double v = a[i] - m;
            d[i] = v * v;
        }
        return Math.sqrt(sum(d) / a.length);
    }

    /** {@code np.dot(a, a)} (BLAS 순서 대신 pairwise 합; 오차 범위 내 동일). */
    public static double dotSelf(double[] a) {
        double[] sq = new double[a.length];
        for (int i = 0; i < a.length; i++) sq[i] = a[i] * a[i];
        return sum(sq);
    }

    /** {@code np.median(a)}. */
    public static double median(double[] a) {
        if (a.length == 0) return Double.NaN;
        double[] s = a.clone();
        Arrays.sort(s);
        int k = s.length / 2;
        if (s.length % 2 == 1) return s[k];
        return (0.0 + s[k - 1] + s[k]) / 2.0;
    }

    /** {@code np.max(np.abs(a))}. */
    public static double maxAbs(double[] a) {
        double m = Double.NEGATIVE_INFINITY;
        for (double v : a) {
            double x = Math.abs(v);
            if (x > m || Double.isNaN(x)) m = x;
            if (Double.isNaN(m)) return m;
        }
        return m;
    }

    /** {@code np.max(a)} (NaN 전파). */
    public static double max(double[] a) {
        double m = Double.NEGATIVE_INFINITY;
        for (double v : a) {
            if (Double.isNaN(v)) return v;
            if (v > m) m = v;
        }
        return m;
    }

    /** {@code np.argmax(a[from:])} + from (첫 최댓값, NaN 우선). */
    public static int argmax(double[] a, int from) {
        int best = from;
        for (int i = from; i < a.length; i++) {
            if (Double.isNaN(a[i])) return i;
            if (a[i] > a[best]) best = i;
        }
        return best;
    }

    /** {@code np.argmin(a[from:to])} + from. */
    public static int argmin(double[] a, int from, int to) {
        int best = from;
        for (int i = from; i < to; i++) {
            if (Double.isNaN(a[i])) return i;
            if (a[i] < a[best]) best = i;
        }
        return best;
    }

    /** {@code np.argmax(a[from:to])} + from. */
    public static int argmax(double[] a, int from, int to) {
        int best = from;
        for (int i = from; i < to; i++) {
            if (Double.isNaN(a[i])) return i;
            if (a[i] > a[best]) best = i;
        }
        return best;
    }

    /** {@code np.fft.rfftfreq(n, d=1/fs)}. */
    public static double[] rfftfreq(int n, double fs) {
        double d = 1.0 / fs;
        double val = 1.0 / (n * d);
        double[] out = new double[n / 2 + 1];
        for (int i = 0; i < out.length; i++) out[i] = i * val;
        return out;
    }

    /** {@code np.fft.fftfreq(n, d=1/fs)}. */
    public static double[] fftfreq(int n, double fs) {
        double d = 1.0 / fs;
        double val = 1.0 / (n * d);
        double[] out = new double[n];
        int pos = (n - 1) / 2 + 1;
        for (int i = 0; i < pos; i++) out[i] = i * val;
        int neg = -(n / 2);
        for (int i = pos; i < n; i++) out[i] = (neg++) * val;
        return out;
    }

    /** {@code np.fft.fftshift(a)}. */
    public static double[] fftshift(double[] a) {
        int n = a.length;
        int shift = n / 2;
        double[] out = new double[n];
        for (int i = 0; i < n; i++) out[(i + shift) % n] = a[i];
        return out;
    }

    /** 배열 - 스칼라. */
    public static double[] minus(double[] a, double s) {
        double[] out = new double[a.length];
        for (int i = 0; i < a.length; i++) out[i] = a[i] - s;
        return out;
    }

    /** 배열 × 스칼라. */
    public static double[] times(double[] a, double s) {
        double[] out = new double[a.length];
        for (int i = 0; i < a.length; i++) out[i] = a[i] * s;
        return out;
    }

    /** 배열 ÷ 스칼라. */
    public static double[] div(double[] a, double s) {
        double[] out = new double[a.length];
        for (int i = 0; i < a.length; i++) out[i] = a[i] / s;
        return out;
    }

    /** 원소 제곱. */
    public static double[] square(double[] a) {
        double[] out = new double[a.length];
        for (int i = 0; i < a.length; i++) out[i] = a[i] * a[i];
        return out;
    }

    /** 원소 제곱근. */
    public static double[] sqrt(double[] a) {
        double[] out = new double[a.length];
        for (int i = 0; i < a.length; i++) out[i] = Math.sqrt(a[i]);
        return out;
    }

    /** 유한값만 남긴 사본. */
    public static double[] finite(double[] a) {
        int c = 0;
        for (double v : a) if (Double.isFinite(v)) c++;
        double[] out = new double[c];
        int j = 0;
        for (double v : a) if (Double.isFinite(v)) out[j++] = v;
        return out;
    }

    /** 원소별 정확 일치({@code np.array_equal}). */
    public static boolean arrayEqual(double[] a, double[] b) {
        if (a == null || b == null || a.length != b.length) return false;
        for (int i = 0; i < a.length; i++) {
            if (a[i] != b[i]) return false;
        }
        return true;
    }

    /** {@code np.arange(n)} 실수 배열. */
    public static double[] arange(int n) {
        double[] out = new double[n];
        for (int i = 0; i < n; i++) out[i] = i;
        return out;
    }
}
