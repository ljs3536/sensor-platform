package com.sensorplatform.dsp;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * MEMS(ADXL) g/LSB 스케일과 주파수·감도 3구간 보정 (compute {@code app/mems.py} 이식).
 */
public final class Mems {

    private Mems() {}

    public static final double DEFAULT_G_PER_LSB = 1.0 / 256.0;
    public static final String SETTING_KEY = "mems_correction";
    public static final String SCALE_SETTING_KEY = "mems_lsb_scale";
    private static final List<String> NUMERIC = List.of(
        "frequency_divisor", "low_hz", "high_hz", "low_sensitivity", "mid_intercept", "mid_slope", "high_sensitivity");

    /** 공장 기본 보정값 (새 사본). */
    public static Map<String, Object> defaults() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("frequency_enabled", true);
        m.put("sensitivity_enabled", true);
        m.put("frequency_divisor", 1.014);
        m.put("low_hz", 60.0);
        m.put("high_hz", 360.0);
        m.put("low_sensitivity", 0.99);
        m.put("mid_intercept", 1.07);
        m.put("mid_slope", 0.0005);
        m.put("high_sensitivity", 0.89);
        return m;
    }

    /** 검증된 보정값 (계산용 형태). */
    public record Correction(
        boolean frequencyEnabled, boolean sensitivityEnabled, double frequencyDivisor,
        double lowHz, double highHz, double lowSensitivity, double midIntercept, double midSlope, double highSensitivity) {

        public static Correction of(Map<String, Object> v) {
            return new Correction(
                (Boolean) v.get("frequency_enabled"), (Boolean) v.get("sensitivity_enabled"),
                (Double) v.get("frequency_divisor"), (Double) v.get("low_hz"), (Double) v.get("high_hz"),
                (Double) v.get("low_sensitivity"), (Double) v.get("mid_intercept"), (Double) v.get("mid_slope"),
                (Double) v.get("high_sensitivity"));
        }
    }

    /** 보정 설정 검증 + 누락 항목 기본값 채움 ({@code validate_mems_correction}). 반환은 저장용 맵. */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> validate(Object values) {
        Map<String, Object> result = defaults();
        if (values instanceof Map<?, ?> m) result.putAll((Map<String, Object>) m);
        for (String name : NUMERIC) {
            double v = Py.toFloat(result.get(name));
            if (!Double.isFinite(v)) throw new DspError("MEMS 보정 " + name + ": 유효한 숫자가 필요합니다.");
            result.put(name, v);
        }
        double div = (Double) result.get("frequency_divisor");
        double lo = (Double) result.get("low_hz");
        double hi = (Double) result.get("high_hz");
        if (div <= 0) throw new DspError("주파수 나눗수는 0보다 커야 합니다.");
        if (!(0 <= lo && lo < hi)) throw new DspError("주파수 경계는 0 <= 하한 < 상한이어야 합니다.");
        if ((Double) result.get("low_sensitivity") <= 0 || (Double) result.get("high_sensitivity") <= 0) {
            throw new DspError("저주파/고주파 감도는 0보다 커야 합니다.");
        }
        double icpt = (Double) result.get("mid_intercept");
        double slope = (Double) result.get("mid_slope");
        for (double f : new double[] {lo, hi}) {
            if (icpt - f * slope <= 0) throw new DspError("중간 구간 전체에서 감도가 양수여야 합니다.");
        }
        result.put("frequency_enabled", Py.truthy(result.get("frequency_enabled")));
        result.put("sensitivity_enabled", Py.truthy(result.get("sensitivity_enabled")));
        return result;
    }

    /** 3구간 감도 응답 계수. */
    public static double[] sensitivity(double[] f, Correction c) {
        double[] out = new double[f.length];
        for (int i = 0; i < f.length; i++) {
            double v = f[i] <= c.lowHz() ? c.lowSensitivity()
                : (f[i] <= c.highHz() ? c.midIntercept() - f[i] * c.midSlope() : c.highSensitivity());
            if (v <= 0) throw new DspError("MEMS 보정 감도가 0 이하입니다.");
            out[i] = v;
        }
        return out;
    }

    /** 감도 보정(측정 주파수 기준) 후 주파수 클럭 보정. */
    public static SignalProc.Spectrum correctedFft(double[] measuredHz, double[] amplitude, Correction c, boolean applySensitivity) {
        double[] freq = measuredHz;
        double[] amp = amplitude;
        if (c.sensitivityEnabled() && applySensitivity) {
            double[] s = sensitivity(freq, c);
            double[] a = new double[amp.length];
            for (int i = 0; i < amp.length; i++) a[i] = amp[i] / s[i];
            amp = a;
        }
        if (c.frequencyEnabled()) freq = Np.div(freq, c.frequencyDivisor());
        return new SignalProc.Spectrum(freq, amp);
    }
}
