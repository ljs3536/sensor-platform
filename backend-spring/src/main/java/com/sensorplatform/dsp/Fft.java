package com.sensorplatform.dsp;

import java.util.concurrent.ConcurrentHashMap;
import org.jtransforms.fft.DoubleFFT_1D;
import pl.edu.icm.jlargearrays.ConcurrencyUtils;

/**
 * NumPy {@code np.fft}(rfft·irfft·fft·ifft)와 같은 정의의 이산 푸리에 변환 (JTransforms).
 * <p>
 * - 정규화는 NumPy 기본값과 같다: 정변환 무정규화, 역변환 1/N.
 * - JTransforms 내부 다중 스레드는 끈다(요청 스레드 하나에서 계산; 서버 동시 요청과 스레드 경합 방지).
 */
public final class Fft {

    static {
        ConcurrencyUtils.setNumberOfThreads(1);
    }

    private static final ConcurrentHashMap<Integer, DoubleFFT_1D> PLANS = new ConcurrentHashMap<>();
    private static final int MAX_PLANS = 64;

    private Fft() {}

    private static DoubleFFT_1D plan(int n) {
        DoubleFFT_1D p = PLANS.get(n);
        if (p != null) return p;
        if (PLANS.size() >= MAX_PLANS) PLANS.clear();
        return PLANS.computeIfAbsent(n, DoubleFFT_1D::new);
    }

    /** 복소 결과 (실수부, 허수부). */
    public record Complex(double[] re, double[] im) {
        public int length() {
            return re.length;
        }

        /** 원소별 크기 |X| ({@code np.abs}). */
        public double[] abs() {
            double[] out = new double[re.length];
            for (int i = 0; i < re.length; i++) out[i] = Math.hypot(re[i], im[i]);
            return out;
        }
    }

    /** {@code np.fft.rfft(x)}: 길이 n/2+1 단측 복소 스펙트럼. */
    public static Complex rfft(double[] x) {
        int n = x.length;
        double[] buf = new double[2 * n];
        for (int i = 0; i < n; i++) buf[2 * i] = x[i];
        plan(n).complexForward(buf);
        int m = n / 2 + 1;
        double[] re = new double[m];
        double[] im = new double[m];
        for (int k = 0; k < m; k++) {
            re[k] = buf[2 * k];
            im[k] = buf[2 * k + 1];
        }
        return new Complex(re, im);
    }

    /** {@code np.fft.irfft(X, n)}: 에르미트 대칭으로 펼쳐 역변환한 실수 신호. DC·Nyquist 허수부는 무시. */
    public static double[] irfft(double[] re, double[] im, int n) {
        double[] buf = new double[2 * n];
        int m = n / 2 + 1;
        for (int k = 0; k < m && k < re.length; k++) {
            buf[2 * k] = re[k];
            boolean realOnly = k == 0 || (n % 2 == 0 && k == n / 2);
            buf[2 * k + 1] = realOnly ? 0.0 : im[k];
        }
        for (int k = 1; k < (n + 1) / 2; k++) {
            if (k < re.length) {
                buf[2 * (n - k)] = re[k];
                buf[2 * (n - k) + 1] = -im[k];
            }
        }
        plan(n).complexInverse(buf, true);
        double[] out = new double[n];
        for (int i = 0; i < n; i++) out[i] = buf[2 * i];
        return out;
    }

    /** {@code np.fft.fft(x)} (실수 입력, 전체 길이 복소 스펙트럼). */
    public static Complex fft(double[] x) {
        int n = x.length;
        double[] buf = new double[2 * n];
        for (int i = 0; i < n; i++) buf[2 * i] = x[i];
        plan(n).complexForward(buf);
        double[] re = new double[n];
        double[] im = new double[n];
        for (int k = 0; k < n; k++) {
            re[k] = buf[2 * k];
            im[k] = buf[2 * k + 1];
        }
        return new Complex(re, im);
    }

    /** {@code np.fft.ifft(X)} (1/N 정규화). */
    public static Complex ifft(Complex spec) {
        int n = spec.length();
        double[] buf = new double[2 * n];
        for (int k = 0; k < n; k++) {
            buf[2 * k] = spec.re()[k];
            buf[2 * k + 1] = spec.im()[k];
        }
        plan(n).complexInverse(buf, true);
        double[] re = new double[n];
        double[] im = new double[n];
        for (int i = 0; i < n; i++) {
            re[i] = buf[2 * i];
            im[i] = buf[2 * i + 1];
        }
        return new Complex(re, im);
    }
}
