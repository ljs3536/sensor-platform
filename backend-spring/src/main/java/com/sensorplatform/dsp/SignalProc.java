package com.sensorplatform.dsp;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 진동 신호처리 핵심 연산 (compute {@code app/signal_proc.py} 이식).
 *
 * - 영위상 주파수 영역 Butterworth HPF/LPF + Gaussian Notch ({@link #spectralFilter}).
 * - 8종 FFT 창함수(NumPy 정의와 동일 수식)와 진폭/에너지 보정.
 * - 단측 FFT Peak, 단일 패킷 Welch PSD, Parseval SRSS 전력, FFT↔IFFT 왕복 검증, 회전 고조파 후보.
 */
public final class SignalProc {

    private SignalProc() {}

    /** 1 g = 9806.65 mm/s². */
    public static final double G0 = 9806.65;
    public static final List<String> FFT_WINDOWS = List.of(
        "Rectangular", "Hann", "Hamming", "Blackman", "Blackman-Harris", "Flat Top", "Bartlett", "Kaiser");
    public static final List<String> WINDOW_CORRECTIONS = List.of("보정 없음", "진폭 보정", "에너지 보정");
    public static final String DEFAULT_WINDOW_CORRECTION = "진폭 보정";
    public static final List<String> PSD_SEGMENTS = List.of("전체", "8192", "4096", "2048", "1024", "512", "256", "128");

    // ------------------------------------------------------------------ 필터
    /** {@code spectral_filter} 인자 묶음 ({@code lpCutoff == null}이면 LPF 우회). */
    public record FilterSpec(
        boolean hpf, double hpCutoff, int hpOrder,
        boolean lpf, Double lpCutoff, int lpOrder,
        boolean notch, double notchCenter, double notchWidth) {

        public static final FilterSpec NONE = new FilterSpec(false, 10.0, 4, false, 3000.0, 4, false, 975.0, 20.0);

        /** 내보내기 설정 JSON용 (Python {@code filter_kwargs} 딕셔너리와 같은 키·순서). */
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("hpf", hpf);
            m.put("hp_cutoff", hpCutoff);
            m.put("hp_order", hpOrder);
            m.put("lpf", lpf);
            m.put("lp_cutoff", lpCutoff);
            m.put("lp_order", lpOrder);
            m.put("notch", notch);
            m.put("notch_center", notchCenter);
            m.put("notch_width", notchWidth);
            return m;
        }
    }

    /** rfft → 응답 곱 → irfft 영위상 필터. 필터가 모두 꺼져 있으면 사본. */
    public static double[] spectralFilter(double[] x, double fs, FilterSpec f) {
        if (x.length < 2 || !(f.hpf() || f.lpf() || f.notch())) return x.clone();
        double[] bins = Np.rfftfreq(x.length, fs);
        double[] resp = new double[bins.length];
        Arrays.fill(resp, 1.0);
        if (f.hpf()) {
            if (!(0 < f.hpCutoff() && f.hpCutoff() < fs / 2.0)) throw new DspError("HPF 컷오프는 Fs/2보다 작아야 합니다");
            int pw = 2 * f.hpOrder();
            for (int i = 0; i < bins.length; i++) {
                double p = bins[i] > 0 ? 1.0 / Math.sqrt(1.0 + pow(f.hpCutoff() / bins[i], pw)) : 0.0;
                resp[i] *= p;
            }
        }
        if (f.lpf() && f.lpCutoff() != null) {
            double lp = f.lpCutoff();
            if (!(0 < lp && lp < fs / 2.0)) throw new DspError("LPF 컷오프는 Fs/2보다 작아야 합니다");
            int pw = 2 * f.lpOrder();
            for (int i = 0; i < bins.length; i++) resp[i] *= 1.0 / Math.sqrt(1.0 + pow(bins[i] / lp, pw));
        }
        if (f.notch()) {
            double c = f.notchCenter();
            double w = f.notchWidth();
            if (!(0 < c && c < fs / 2.0 && 0 < w && w < fs / 2.0)) {
                throw new DspError("Notch 주파수/폭은 0~Fs/2 안으로 설정하세요");
            }
            double sigma = w / (2.0 * Math.sqrt(2.0 * Math.log(2.0)));
            for (int i = 0; i < bins.length; i++) {
                double z = (bins[i] - c) / sigma;
                resp[i] *= 1.0 - Math.exp(-0.5 * (z * z));
            }
        }
        Fft.Complex spec = Fft.rfft(x);
        double[] re = spec.re();
        double[] im = spec.im();
        for (int i = 0; i < resp.length; i++) {
            re[i] *= resp[i];
            im[i] *= resp[i];
        }
        return Fft.irfft(re, im, x.length);
    }

    /** NumPy {@code float ** int} 고속 경로(지수 2 → 제곱)와 같은 거듭제곱. */
    private static double pow(double base, int exp) {
        return exp == 2 ? base * base : Math.pow(base, exp);
    }

    // ------------------------------------------------------------------ 창함수
    private static final ConcurrentHashMap<String, double[]> WINDOW_CACHE = new ConcurrentHashMap<>();

    /** 캐시된 창함수 가중치의 사본. */
    public static double[] fftWindow(int n, String name, double beta) {
        String key = n + "|" + name + "|" + Double.doubleToLongBits(beta);
        double[] w = WINDOW_CACHE.get(key);
        if (w == null) {
            if (WINDOW_CACHE.size() >= 64) WINDOW_CACHE.clear();
            w = computeWindow(n, name, beta);
            WINDOW_CACHE.put(key, w);
        }
        return w.clone();
    }

    public static double[] fftWindow(int n, String name) {
        return fftWindow(n, name, 8.6);
    }

    private static double[] computeWindow(int n, String name, double beta) {
        switch (name) {
            case "Rectangular": {
                double[] w = new double[n];
                Arrays.fill(w, 1.0);
                return w;
            }
            case "Hamming":
                return cosineWindow(n, 0.54, 0.46, 0.0);
            case "Blackman":
                return cosineWindow(n, 0.42, 0.5, 0.08);
            case "Bartlett":
                return bartlett(n);
            case "Kaiser":
                return kaiser(n, beta);
            case "Blackman-Harris": {
                double[] w = new double[n];
                double den = Math.max(1, n - 1);
                for (int i = 0; i < n; i++) {
                    double a = i * 2.0 * Math.PI / den;
                    w[i] = 0.35875 - 0.48829 * Math.cos(a) + 0.14128 * Math.cos(2.0 * a) - 0.01168 * Math.cos(3.0 * a);
                }
                return w;
            }
            case "Flat Top": {
                double[] w = new double[n];
                double den = Math.max(1, n - 1);
                for (int i = 0; i < n; i++) {
                    double a = i * 2.0 * Math.PI / den;
                    w[i] = 0.21557895 - 0.41663158 * Math.cos(a) + 0.277263158 * Math.cos(2.0 * a)
                        - 0.083578947 * Math.cos(3.0 * a) + 0.006947368 * Math.cos(4.0 * a);
                }
                return w;
            }
            default:
                return cosineWindow(n, 0.5, 0.5, 0.0);
        }
    }

    /** NumPy hanning/hamming/blackman: n = arange(1-M, M, 2). */
    private static double[] cosineWindow(int m, double a0, double a1, double a2) {
        if (m < 1) return new double[0];
        if (m == 1) return new double[] {1.0};
        double[] w = new double[m];
        double mm = m;
        for (int i = 0; i < m; i++) {
            double n = (1 - mm) + 2.0 * i;
            double v = a0 + a1 * Math.cos(Math.PI * n / (mm - 1));
            if (a2 != 0.0) v = v + a2 * Math.cos(2.0 * Math.PI * n / (mm - 1));
            w[i] = v;
        }
        return w;
    }

    private static double[] bartlett(int m) {
        if (m < 1) return new double[0];
        if (m == 1) return new double[] {1.0};
        double[] w = new double[m];
        double mm = m;
        for (int i = 0; i < m; i++) {
            double n = (1 - mm) + 2.0 * i;
            w[i] = n <= 0 ? 1 + n / (mm - 1) : 1 - n / (mm - 1);
        }
        return w;
    }

    private static double[] kaiser(int m, double beta) {
        if (m == 1) return new double[] {1.0};
        if (m < 1) return new double[0];
        double[] w = new double[m];
        double alpha = (m - 1) / 2.0;
        double den = i0(beta);
        for (int i = 0; i < m; i++) {
            double r = (i - alpha) / alpha;
            w[i] = i0(beta * Math.sqrt(1 - r * r)) / den;
        }
        return w;
    }

    // NumPy np.i0 (Cephes Chebyshev 근사) 계수
    private static final double[] I0A = {
        -4.4153416464793395e-18, 3.3307945188222384e-17, -2.431279846547955e-16, 1.715391285555133e-15,
        -1.1685332877993451e-14, 7.676185498604936e-14, -4.856446783111929e-13, 2.95505266312964e-12,
        -1.726826291441556e-11, 9.675809035373237e-11, -5.189795601635263e-10, 2.6598237246823866e-09,
        -1.300025009986248e-08, 6.046995022541919e-08, -2.670793853940612e-07, 1.1173875391201037e-06,
        -4.4167383584587505e-06, 1.6448448070728896e-05, -5.754195010082104e-05, 0.00018850288509584165,
        -0.0005763755745385824, 0.0016394756169413357, -0.004324309995050576, 0.010546460394594998,
        -0.02373741480589947, 0.04930528423967071, -0.09490109704804764, 0.17162090152220877,
        -0.3046826723431984, 0.6767952744094761};
    private static final double[] I0B = {
        -7.233180487874754e-18, -4.830504485944182e-18, 4.46562142029676e-17, 3.461222867697461e-17,
        -2.8276239805165836e-16, -3.425485619677219e-16, 1.7725601330565263e-15, 3.8116806693526224e-15,
        -9.554846698828307e-15, -4.150569347287222e-14, 1.54008621752141e-14, 3.8527783827421426e-13,
        7.180124451383666e-13, -1.7941785315068062e-12, -1.3215811840447713e-11, -3.1499165279632416e-11,
        1.1889147107846439e-11, 4.94060238822497e-10, 3.3962320257083865e-09, 2.266668990498178e-08,
        2.0489185894690638e-07, 2.8913705208347567e-06, 6.889758346916825e-05, 0.0033691164782556943,
        0.8044904110141088};

    private static double chbevl(double x, double[] vals) {
        double b0 = vals[0];
        double b1 = 0.0;
        double b2 = 0.0;
        for (int i = 1; i < vals.length; i++) {
            b2 = b1;
            b1 = b0;
            b0 = x * b1 - b2 + vals[i];
        }
        return 0.5 * (b0 - b2);
    }

    /** NumPy {@code np.i0}. */
    static double i0(double x) {
        x = Math.abs(x);
        if (x <= 8.0) return Math.exp(x) * chbevl(x / 2.0 - 2, I0A);
        return Math.exp(x) * chbevl(32.0 / x - 2.0, I0B) / Math.sqrt(x);
    }

    // ------------------------------------------------------------------ 창 보정
    public static String windowCorrectionMode(Object value) {
        String text = Py.strOrEmpty(value).strip();
        return WINDOW_CORRECTIONS.contains(text) ? text : DEFAULT_WINDOW_CORRECTION;
    }

    /** 진폭 보정 대비 지정 보정 모드의 상대 배율. */
    public static double windowCorrectionRatio(double[] w, String mode) {
        if (w.length < 2) return 1.0;
        double gain = Np.sum(w);
        String m = windowCorrectionMode(mode);
        if (m.equals("보정 없음")) return gain / w.length;
        if (m.equals("에너지 보정")) return gain / Math.sqrt(w.length * Np.sum(Np.square(w)));
        return 1.0;
    }

    /** UI 표시용 보정계수 문구. */
    public static String windowCorrectionLabel(double[] w, String mode) {
        int n = w.length;
        if (n < 2) return "보정계수: 데이터 대기";
        String m = windowCorrectionMode(mode);
        String formula;
        double factor;
        if (m.equals("보정 없음")) {
            formula = "C=1";
            factor = 1.0;
        } else if (m.equals("에너지 보정")) {
            formula = "C=√(N/Σw²)";
            factor = 1.0 / Math.sqrt(Np.mean(Np.square(w)));
        } else {
            formula = "C=N/Σw";
            factor = 1.0 / Np.mean(w);
        }
        if (!(Double.isFinite(factor) && factor > 0)) return "보정계수: 유효하지 않은 Window";
        return formula + " = ×" + Py.f(factor, 4) + " (N=" + n + ")";
    }

    public static double srssWindowRatio(double[] w, String mode) {
        if (windowCorrectionMode(mode).equals("보정 없음")) return Math.sqrt(Np.mean(Np.square(w)));
        return 1.0;
    }

    public static String srssModeText(String mode) {
        return windowCorrectionMode(mode).equals("보정 없음") ? "보정 없음" : "에너지 보정";
    }

    // ------------------------------------------------------------------ FFT / PSD
    /** 주파수 축(Hz)과 값 배열 쌍. */
    public record Spectrum(double[] freq, double[] amp) {}

    /** 중앙 절단 + DC 제거 + 창함수 후 단측 FFT Peak 진폭. */
    public static Spectrum fftPeak(double[] x, double fs, String window, Integer windowSize, double beta, String correction) {
        int n = windowSize == null ? x.length : Math.min(x.length, Math.max(2, windowSize));
        if (n < 2) return new Spectrum(new double[0], new double[0]);
        int offset = (x.length - n) / 2;
        double[] arr = Arrays.copyOfRange(x, offset, offset + n);
        arr = Np.minus(arr, Np.mean(arr));
        double[] win = fftWindow(n, window, beta);
        double scale = Np.sum(win);
        if (scale <= 0) throw new DspError("FFT 창 함수 합계가 0입니다.");
        double ratio = windowCorrectionRatio(win, correction);
        double[] z = new double[n];
        for (int i = 0; i < n; i++) z[i] = arr[i] * win[i];
        double[] mag = Fft.rfft(z).abs();
        for (int i = 0; i < mag.length; i++) mag[i] = 2.0 * mag[i] / scale * ratio;
        mag[0] /= 2.0;
        if (n % 2 == 0) mag[mag.length - 1] /= 2.0;
        return new Spectrum(Np.rfftfreq(n, fs), mag);
    }

    public static Spectrum fftPeak(double[] x, double fs, String window, Integer windowSize, double beta) {
        return fftPeak(x, fs, window, windowSize, beta, DEFAULT_WINDOW_CORRECTION);
    }

    /** Welch 결과 (주파수, 평균 단측 PSD 밀도, 쓴 구간 수). */
    public record Psd(double[] freq, double[] power, int used) {}

    /** 단일 패킷 오버랩 구간 평균 단측 Welch PSD (unit²/Hz). */
    public static Psd welchPacketPsd(double[] x, double fs, String window, Integer segment, double overlap, double beta, Integer maxSegments) {
        int n = segment == null ? x.length : segment;
        if (!Double.isFinite(fs) || fs <= 0 || n < 2 || n > x.length) {
            throw new DspError("PSD 구간 N은 2 이상, 패킷 샘플 수 이하여야 합니다.");
        }
        if (!Double.isFinite(overlap) || !(0 <= overlap && overlap < 100)) {
            throw new DspError("Overlap은 0 이상 100 미만이어야 합니다.");
        }
        double[] w = fftWindow(n, window, beta);
        double power = Np.dotSelf(w);
        if (power <= 0 || !Double.isFinite(power)) throw new DspError("PSD Window 에너지 오류");
        int step = Math.max(1, n - (int) (n * overlap / 100.0));
        double[] total = new double[n / 2 + 1];
        int count = 0;
        double den = fs * power;
        double[] z = new double[n];
        for (int start = 0; start < x.length - n + 1; start += step) {
            if (maxSegments != null && count >= maxSegments) break;
            double m = Np.mean(Arrays.copyOfRange(x, start, start + n));
            for (int i = 0; i < n; i++) z[i] = (x[start + i] - m) * w[i];
            double[] a = Fft.rfft(z).abs();
            int last = a.length;
            for (int k = 0; k < last; k++) {
                double p = a[k] * a[k] / den;
                boolean inner = n % 2 == 0 ? (k >= 1 && k < last - 1) : k >= 1;
                total[k] += inner ? p * 2.0 : p;
            }
            count++;
        }
        if (count == 0) throw new DspError("PSD 구간을 하나도 쓰지 못했습니다.");
        for (int k = 0; k < total.length; k++) total[k] = total[k] / count;
        return new Psd(Np.rfftfreq(n, fs), total, count);
    }

    /** 단측 FFT Peak 진폭 → Parseval 단일 축 평균제곱 전력(RMS²). */
    public static double srssAxisPower(double[] peak, int n, double[] window) {
        if (n < 2 || window.length != n || peak.length != n / 2 + 1) throw new DspError("SRSS: FFT N/Window mismatch");
        for (double v : peak) {
            if (!Double.isFinite(v)) throw new DspError("SRSS: FFT N/Window mismatch");
        }
        double den = n * Np.sum(Np.square(window));
        if (den <= 0) throw new DspError("SRSS: invalid window");
        double[] terms = new double[peak.length];
        for (int i = 0; i < peak.length; i++) {
            double wgt = i == 0 ? 0.0 : (n % 2 == 0 && i == peak.length - 1 ? 1.0 : 0.5);
            terms[i] = wgt * peak[i] * peak[i];
        }
        double sw = Np.sum(window);
        return Np.sum(terms) * (sw * sw) / den;
    }

    // ------------------------------------------------------------------ IFFT 왕복 검증
    /** FFT → IFFT 왕복 복원 진단 (fft-check). */
    public static Map<String, Object> fftRoundtripDiagnostic(double[] x, double fs) {
        if (x.length < 2 || fs <= 0 || !Double.isFinite(fs)) throw new DspError("유효한 RAW 샘플과 Fs가 필요합니다.");
        for (double v : x) {
            if (!Double.isFinite(v)) throw new DspError("유효한 RAW 샘플과 Fs가 필요합니다.");
        }
        int n = x.length;
        Fft.Complex spectrum = Fft.fft(x);
        Fft.Complex rec = Fft.ifft(spectrum);
        double g = n;
        double[] f = Np.fftshift(Np.fftfreq(n, fs));
        double[] mag = Np.div(Np.fftshift(spectrum.abs()), g);
        double[] singleF = Np.rfftfreq(n, fs);
        double[] full = spectrum.abs();
        double[] single = new double[n / 2 + 1];
        for (int i = 0; i < single.length; i++) {
            double v = full[i] / g;
            boolean inner = n % 2 == 0 ? (i >= 1 && i < single.length - 1) : i >= 1;
            single[i] = inner ? v * 2.0 : v;
        }
        double[] err = new double[n];
        double maxErr = 0.0;
        double maxImag = 0.0;
        boolean passed = true;
        for (int i = 0; i < n; i++) {
            err[i] = rec.re()[i] - x[i];
            maxErr = Math.max(maxErr, Math.abs(err[i]));
            maxImag = Math.max(maxImag, Math.abs(rec.im()[i]));
            if (!(Math.abs(rec.re()[i] - x[i]) <= 1e-8 + 1e-10 * Math.abs(x[i]))) passed = false;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("f", f);
        out.put("magnitude", mag);
        out.put("single_f", singleF);
        out.put("single_magnitude", single);
        out.put("max_error", maxErr);
        out.put("rms_error", Math.sqrt(Np.mean(Np.square(err))));
        out.put("imag_error", maxImag);
        out.put("passed", passed);
        out.put("gain", g);
        out.put("fs", fs);
        out.put("n", n);
        return out;
    }

    public static String fftDiagnosticText(Map<String, Object> d, String label) {
        return label + " | N=" + Py.comma(((Number) d.get("n")).longValue()) + " / Fs=" + Py.g((Double) d.get("fs")) + " Hz | "
            + "IFFT " + (Boolean.TRUE.equals(d.get("passed")) ? "PASS" : "FAIL") + " | "
            + "최대 오차=" + Py.e((Double) d.get("max_error"), 3) + " Count | RMS 오차=" + Py.e((Double) d.get("rms_error"), 3)
            + " | 잔류 허수=" + Py.e((Double) d.get("imag_error"), 3);
    }

    // ------------------------------------------------------------------ 회전 고조파
    /** 회전부품 차수 후보 (점수, 부품 수, 기본 주파수, 일치 고조파 수). */
    public record RotCandidate(double score, int count, double baseHz, int matched) {}

    /** RPM과 FFT 피크를 대조한 상위 5개 후보. */
    public static List<RotCandidate> rotatingCandidates(double[] f, double[] a, double rpm) {
        int minCount = 2;
        int maxCount = 48;
        List<RotCandidate> results = new ArrayList<>();
        if (rpm <= 0 || f.length < 5) return results;
        List<Integer> peakList = new ArrayList<>();
        for (int i = 1; i < a.length - 1; i++) {
            if (a[i] > a[i - 1] && a[i] >= a[i + 1]) peakList.add(i);
        }
        if (peakList.isEmpty()) return results;
        List<Double> pos = new ArrayList<>();
        for (double v : a) if (v > 0) pos.add(v);
        double floor = 0.0;
        if (!pos.isEmpty()) {
            double[] arr = new double[pos.size()];
            for (int i = 0; i < arr.length; i++) arr[i] = pos.get(i);
            floor = Np.median(arr);
        }
        double amax = Np.max(a);
        double cut = Math.max(3.0 * floor, 0.015 * amax);
        List<Integer> kept = new ArrayList<>();
        for (int p : peakList) if (a[p] >= cut) kept.add(p);
        kept.sort((p, q) -> {
            int c = Double.compare(a[p], a[q]);
            return c != 0 ? c : Integer.compare(p, q);
        });
        if (kept.size() > 120) kept = new ArrayList<>(kept.subList(kept.size() - 120, kept.size()));
        double[] diffs = new double[f.length - 1];
        for (int i = 0; i < diffs.length; i++) diffs[i] = f[i + 1] - f[i];
        double df = Np.median(diffs);
        double rot = rpm / 60.0;
        double fLast = f[f.length - 1];
        double maxA = Math.max(amax, 1e-12);
        for (int count = minCount; count <= maxCount; count++) {
            double base = rot * count;
            if (base >= fLast - df) continue;
            double score = 0.0;
            List<Integer> matchedH = new ArrayList<>();
            int hmax = (int) Math.min(5, Math.floor(fLast / base));
            for (int h = 1; h <= hmax; h++) {
                double target = base * h;
                double tol = Math.max(1.5 * df, 0.015 * target);
                int j = -1;
                for (int p : kept) {
                    if (Math.abs(f[p] - target) <= tol && (j < 0 || a[p] > a[j])) j = p;
                }
                if (j < 0) continue;
                double ratio = a[j] / maxA;
                double proximity = Math.max(0.0, 1.0 - Math.abs(f[j] - target) / tol);
                score += Math.pow(ratio, 0.5) * (0.5 + 0.5 * proximity) / Math.pow(h, 0.6);
                matchedH.add(h);
            }
            if (!matchedH.isEmpty()) {
                score *= matchedH.contains(1) ? 1.0 : 0.35;
                score *= 1.0 + 0.18 * Math.min(matchedH.size() - 1, 3);
                results.add(new RotCandidate(score, count, base, matchedH.size()));
            }
        }
        results.sort((p, q) -> {
            int c = Double.compare(q.score(), p.score());
            if (c != 0) return c;
            c = Integer.compare(q.count(), p.count());
            return c != 0 ? c : Double.compare(q.baseHz(), p.baseHz());
        });
        return results.size() > 5 ? new ArrayList<>(results.subList(0, 5)) : results;
    }
}
