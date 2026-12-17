package com.sensorplatform.dsp;

import java.util.AbstractList;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 진동 AI(Phase E, {@code vib_protonet}) 특징 추출: 패킷 → g 환산 Welch PSD → 고정 주파수 격자의 log10 값.
 * <p>
 * 처리 순서(채널마다, ADXL은 X·Y·Z 각각, PIEZO는 1채널):
 * <ol>
 *   <li>HEX → int16 Count, Fs ({@link Decode#decodeVibrationHex})</li>
 *   <li>DC 제거 → 스펙트럼 필터(HPF/LPF/Notch) → 창함수 → Welch PSD ({@link VibrationEngine#statPsdAxis})</li>
 *   <li>g 환산: ADXL은 {@code g_per_lsb} + MEMS 주파수 보정, PIEZO는 {@code vmax/amax/sensitivity} (통계 화면과 같은 식)</li>
 *   <li>0~{@code fMaxHz}를 {@code bins}개 균등 대역으로 나눠 대역 평균(대역에 원본 점이 없으면 선형 보간)</li>
 *   <li>{@code log10(max(PSD, logFloor))}: 진폭 수십 배 차이를 고르게 보도록 로그 축</li>
 * </ol>
 * 학습 때 위 설정을 {@link #buildConfig}로 고정해 {@code ai_model.preprocess_config}에 저장하고, 추론은 전역 설정이
 * 바뀌어도 반드시 그 모델의 스냅샷으로 특징을 만든다(설계 5.1 "전처리 동일성"). 원본 LDMS는 Count 파형을 그대로
 * 넣었지만 장치마다 감도·Fs가 달라 같은 진동이 다른 입력이 되므로 g 환산 스펙트럼을 쓴다.
 * <p>
 * HOKO({@code vib_hoko})는 스펙트럼이 아니라 <b>g 환산 원시 파형</b>을 쓴다(모델이 직접 32대역 포락선을 만든다).
 * DC 제거 + g 환산만 하고 HPF/LPF는 적용하지 않는다 — HOKO는 0~나이퀴스트 전 대역을 균등 분할해 보므로
 * LPF를 걸면 대부분 대역이 0이 된다. MEMS 주파수 보정도 스펙트럼 단계 보정이라 파형에는 적용하지 않는다.
 * 학습 표본의 Fs는 모두 같아야 하고, 추론 표본도 같은 Fs·최소 같은 길이여야 한다(앞쪽 학습 길이만큼 사용).
 */
public final class VibFeatures {

    public static final int VERSION = 1;
    public static final String ARCH = "vib_protonet";
    public static final String ARCH_HOKO = "vib_hoko";
    public static final List<String> ARCHES = List.of(ARCH, ARCH_HOKO);
    /** HOKO 관측에 필요한 최소 파형 길이(모델 COORDS×2). */
    public static final int HOKO_MIN_SAMPLES = 512;
    public static final String DOMAIN = "vibration";
    /** 주파수 격자 최대 칸 수. CNN이 길이를 1/16로 줄이므로 16의 배수로 맞춘다. */
    public static final int MAX_BINS = 512;
    public static final int MIN_BINS = 64;
    /** log10 하한(g²/Hz). 필터로 0이 된 대역이 -∞가 되지 않게 한다. */
    public static final double LOG_FLOOR = 1e-12;
    /** Welch 세그먼트 후보(짧은 것부터). */
    private static final int[] SEGMENTS = {256, 512, 1024, 2048, 4096};
    /** 세그먼트를 고를 때 지킬 최소 주파수 칸 수. 못 지키면 패킷 전체를 1구간으로 쓴다. */
    static final int TARGET_BINS = 128;

    public static final List<String> ADXL_CHANNELS = List.of("X", "Y", "Z");
    public static final List<String> PIEZO_CHANNELS = List.of("PIEZO");

    private VibFeatures() {}

    /** 센서 종류별 채널 이름(학습·추론 입력 순서). */
    public static List<String> channels(String sensorType) {
        return switch (sensorType == null ? "" : sensorType.toUpperCase()) {
            case "ADXL" -> ADXL_CHANNELS;
            case "PIEZO" -> PIEZO_CHANNELS;
            default -> throw new DspError("진동 AI는 PIEZO·ADXL만 지원합니다: " + sensorType);
        };
    }

    /** 측정 1건(PIEZO 패킷 1개 또는 ADXL X/Y/Z 세트)의 채널별 원본 패킷 행. */
    public record Measurement(String sensorType, Map<String, Map<String, Object>> rows) {
        public Map<String, Object> row(String channel) {
            Map<String, Object> r = rows.get(channel);
            if (r == null) throw new DspError(channel + " 축 패킷이 없습니다");
            return r;
        }
    }

    /** 한 채널 디코드 결과. */
    record Wave(double[] samples, double fs) {}

    static Wave decode(String sensorType, Map<String, Object> row) {
        boolean newProtocol = "ADXL".equals(sensorType) || Py.truthy(row.get("acq_status"));
        Decode.Vib v = Decode.decodeVibrationHex(sensorType, row.get("sensor_data_hex"), row.get("sample_rate"),
            row.get("sample_count"), newProtocol);
        if (v.samples().length < 2 || !Double.isFinite(v.fs()) || v.fs() <= 0) throw new DspError(sensorType + ": 샘플/Fs 오류");
        return new Wave(v.samples(), v.fs());
    }

    /**
     * 학습 데이터로 전처리 스냅샷을 만든다.
     *
     * @param statSettings 활성 통계 기준({@code stat_profile.settings}) — 필터·창·g 환산·MEMS 보정을 그대로 가져온다
     * @param samples      학습 측정 목록(최소 Fs·샘플 수로 주파수 상한·세그먼트를 정한다)
     */
    public static Map<String, Object> buildConfig(String sensorType, Map<String, Object> statSettings, List<Measurement> samples,
                                                  Long statProfileId) {
        return buildConfig(sensorType, ARCH, statSettings, samples, statProfileId);
    }

    /** 모델 구조별 전처리 스냅샷: {@code vib_protonet}(log10 PSD) / {@code vib_hoko}(g 파형). */
    public static Map<String, Object> buildConfig(String sensorType, String arch, Map<String, Object> statSettings,
                                                  List<Measurement> samples, Long statProfileId) {
        if (ARCH_HOKO.equals(arch)) return buildHokoConfig(sensorType, statSettings, samples, statProfileId);
        if (!ARCH.equals(arch)) throw new DspError("지원하지 않는 진동 모델 구조입니다: " + arch);
        List<String> chans = channels(sensorType);
        if (samples.isEmpty()) throw new DspError("학습 데이터가 없습니다");
        double minFs = Double.POSITIVE_INFINITY;
        int minN = Integer.MAX_VALUE;
        for (Measurement m : samples) {
            for (String ch : chans) {
                Wave w = decode(sensorType, m.row(ch));
                minFs = Math.min(minFs, w.fs());
                minN = Math.min(minN, w.samples().length);
            }
        }
        Map<String, Object> settings = Opts.deepCopy(statSettings == null ? Map.of() : statSettings);
        double nyquist = minFs / 2.0;
        Map<String, Object> filters = Py.truthy(settings.get("filters")) ? Opts.map(settings.get("filters")) : VibrationEngine.defaultStatFilters();
        Map<String, Object> lpf = Py.truthy(filters.get("lpf")) ? Opts.map(filters.get("lpf")) : Opts.map(null);
        double lpfHz = lpf.containsKey("hz") ? Py.toFloat(lpf.get("hz")) : 0.0;
        double fMax = (Py.truthy(lpf.get("on")) && lpfHz > 0 && lpfHz < nyquist) ? lpfHz : nyquist;

        // 평균 횟수를 늘리면(짧은 세그먼트) 정상 표본 사이 흔들림이 줄지만 주파수 해상도가 떨어진다.
        // 50% 겹침으로 3구간 이상(세그먼트 ≤ N/2)이면서 상한까지 TARGET_BINS칸 이상 나오는 가장 짧은 세그먼트를 쓴다.
        // 예) ADXL 3200Hz×512 → 전체 1구간(160칸), PIEZO 25600Hz×8192(LPF 1000Hz) → 4096(160칸).
        Integer segment = null;
        for (int s : SEGMENTS) {
            if (s * 2 <= minN && Math.floor(fMax / (minFs / s)) >= TARGET_BINS) {
                segment = s;
                break;
            }
        }
        int segLen = segment == null ? minN : segment;
        int nativeBins = (int) Math.floor(fMax / (minFs / segLen));
        int bins = Math.min(MAX_BINS, nativeBins) / 16 * 16;
        if (bins < MIN_BINS) {
            throw new DspError("주파수 해상도가 부족해 진동 특징을 만들 수 없습니다(패킷 샘플 " + minN + "개, 상한 " + Math.round(fMax) + "Hz)");
        }
        Map<String, Object> psd = Opts.of("segment", segment == null ? "전체" : String.valueOf(segment), "overlap", 50.0, "target", 30);

        Map<String, Object> cfg = new LinkedHashMap<>();
        cfg.put("version", VERSION);
        cfg.put("arch", ARCH);
        cfg.put("sensorType", sensorType);
        cfg.put("channels", chans);
        cfg.put("unit", "g");
        cfg.put("spectrum", "welch_psd_log10");
        cfg.put("fMaxHz", fMax);
        cfg.put("bins", bins);
        cfg.put("logFloor", LOG_FLOOR);
        cfg.put("minFsHz", minFs);
        cfg.put("minSamples", minN);
        cfg.put("psd", psd);
        cfg.put("settings", settings);
        cfg.put("statProfileId", statProfileId);
        return cfg;
    }

    /** HOKO 스냅샷: 채널·Fs·사용 길이(학습 표본 최소 길이)·Count→g 배율. 통계 설정은 SRSS(정지 판정)용으로 같이 둔다. */
    static Map<String, Object> buildHokoConfig(String sensorType, Map<String, Object> statSettings, List<Measurement> samples,
                                               Long statProfileId) {
        List<String> chans = channels(sensorType);
        if (samples.isEmpty()) throw new DspError("학습 데이터가 없습니다");
        Double fs = null;
        int minN = Integer.MAX_VALUE;
        for (Measurement m : samples) {
            for (String ch : chans) {
                Wave w = decode(sensorType, m.row(ch));
                if (fs == null) fs = w.fs();
                else if (Math.abs(w.fs() - fs) > 1e-6 * fs) {
                    throw new DspError("HOKO 학습 표본의 Fs가 섞여 있습니다(" + Math.round(fs) + "Hz, " + Math.round(w.fs()) + "Hz). 같은 Fs 표본만 고르세요.");
                }
                minN = Math.min(minN, w.samples().length);
            }
        }
        if (minN < HOKO_MIN_SAMPLES) {
            throw new DspError("HOKO는 패킷당 샘플이 " + HOKO_MIN_SAMPLES + "개 이상이어야 합니다(현재 " + minN + "개)");
        }
        Map<String, Object> settings = Opts.deepCopy(statSettings == null ? Map.of() : statSettings);
        Map<String, Object> cfg = new LinkedHashMap<>();
        cfg.put("version", VERSION);
        cfg.put("arch", ARCH_HOKO);
        cfg.put("sensorType", sensorType);
        cfg.put("channels", chans);
        cfg.put("unit", "g");
        cfg.put("input", "wave");
        cfg.put("fsHz", fs);
        cfg.put("samples", minN);
        cfg.put("gPerCount", gPerCount(sensorType, settings));
        cfg.put("settings", settings);
        cfg.put("statProfileId", statProfileId);
        return cfg;
    }

    /** Count → g 배율(통계 화면과 같은 식): ADXL {@code g_per_lsb}, PIEZO {@code 1000·vmax/amax/sensitivity}. */
    static double gPerCount(String sensorType, Map<String, Object> settings) {
        if ("PIEZO".equalsIgnoreCase(sensorType)) {
            Map<String, Object> p = Py.truthy(settings.get("piezo")) ? Opts.map(settings.get("piezo")) : VibrationEngine.defaultStatPiezo();
            return 1000.0 * Py.num(p.get("vmax"), 3.89) / Py.num(p.get("amax"), 4096.0) / Py.num(p.get("sensitivity"), 100.0);
        }
        return Py.num(settings.get("g_per_lsb"), Mems.DEFAULT_G_PER_LSB);
    }

    /** HOKO 특징: 채널별 g 파형(DC 제거, 학습 길이만큼). */
    @SuppressWarnings("unchecked")
    static List<List<Double>> hokoFeatures(Measurement m, Map<String, Object> cfg) {
        String sensorType = Py.str(cfg.get("sensorType"));
        double fs = Py.toFloat(cfg.get("fsHz"));
        int n = (int) Py.toInt(cfg.get("samples"));
        double scale = Py.toFloat(cfg.get("gPerCount"));
        List<List<Double>> out = new ArrayList<>();
        for (String ch : (List<String>) cfg.get("channels")) {
            Wave w = decode(sensorType, m.row(ch));
            if (Math.abs(w.fs() - fs) > 1e-6 * fs) {
                throw new DspError(ch + " Fs " + Math.round(w.fs()) + "Hz가 학습 Fs " + Math.round(fs) + "Hz와 다릅니다");
            }
            if (w.samples().length < n) {
                throw new DspError(ch + " 샘플 수 " + w.samples().length + "개가 학습 길이 " + n + "개보다 적습니다");
            }
            double mean = 0;
            for (int i = 0; i < n; i++) mean += w.samples()[i];
            mean /= n;
            float[] g = new float[n];
            for (int i = 0; i < n; i++) g[i] = (float) ((w.samples()[i] - mean) * scale);
            out.add(new FloatList(g));
        }
        return out;
    }

    /**
     * {@code float[]}를 감싼 읽기 전용 {@code List<Double>}. PIEZO 8192점×수백 건 파형을 상자형 Double로 들고 있지 않게 하고,
     * JSON으로는 float의 짧은 십진 표현(약 9자리)으로 나가게 한다.
     */
    static final class FloatList extends AbstractList<Double> {
        private final float[] a;

        FloatList(float[] a) {
            this.a = a;
        }

        @Override
        public Double get(int i) {
            return Double.valueOf(Float.toString(a[i]));
        }

        @Override
        public int size() {
            return a.length;
        }
    }

    /** 스냅샷으로 측정 1건의 특징 {@code [채널][값]}을 만든다. 학습과 맞지 않는 패킷(Fs·길이)은 {@link DspError}. */
    @SuppressWarnings("unchecked")
    public static List<List<Double>> features(Measurement m, Map<String, Object> cfg) {
        String sensorType = Py.str(cfg.get("sensorType"));
        if (!sensorType.equalsIgnoreCase(m.sensorType())) {
            throw new DspError("모델 센서 종류(" + sensorType + ")와 데이터(" + m.sensorType() + ")가 다릅니다");
        }
        if (((Number) cfg.getOrDefault("version", 0)).intValue() != VERSION) {
            throw new DspError("지원하지 않는 진동 전처리 버전입니다: " + cfg.get("version"));
        }
        if (ARCH_HOKO.equals(Py.str(cfg.get("arch")))) return hokoFeatures(m, cfg);
        double fMax = Py.toFloat(cfg.get("fMaxHz"));
        int bins = (int) Py.toInt(cfg.get("bins"));
        double floor = Py.toFloat(cfg.get("logFloor"));
        Map<String, Object> psd = Opts.map(cfg.get("psd"));
        Map<String, Object> settings = Opts.deepCopy(Opts.map(cfg.get("settings")));
        settings.put("psd", psd);
        String seg = Py.str(psd.get("segment"));
        int target = (int) Py.toInt(psd.getOrDefault("target", 30));

        List<List<Double>> out = new ArrayList<>();
        for (String ch : (List<String>) cfg.get("channels")) {
            Wave w = decode(sensorType, m.row(ch));
            if (w.fs() / 2.0 < fMax * (1 - 1e-9)) {
                throw new DspError(ch + " Fs " + Math.round(w.fs()) + "Hz로는 학습 주파수 상한 " + Math.round(fMax) + "Hz까지 볼 수 없습니다");
            }
            if (!"전체".equals(seg) && w.samples().length < Integer.parseInt(seg)) {
                throw new DspError(ch + " 샘플 수 " + w.samples().length + "개가 학습 PSD 구간(" + seg + ")보다 적습니다");
            }
            Map<String, Object> opts = VibrationEngine.statOptionsForFs(settings, w.fs());
            AnalysisCurves.AxisPsd ap = VibrationEngine.statPsdAxis(sensorType, w.samples(), w.fs(), opts, "g", target);
            if (ap.used() < 1 || ap.freq().length < 2) throw new DspError(ch + ": PSD 구간 부족");
            double[] grid = toGrid(ap.freq(), ap.density(), fMax, bins);
            List<Double> row = new ArrayList<>(bins);
            for (double v : grid) row.add(Math.log10(Math.max(Double.isFinite(v) ? v : 0.0, floor)));
            out.add(row);
        }
        return out;
    }

    /**
     * 설비 정지(유휴) 판정용 3축 합성 속도 SRSS(mm/s). 스냅샷의 통계 설정으로 계산한다(통계 화면 값과 같은 식).
     */
    public static double srssMms(Measurement m, Map<String, Object> cfg) {
        Map<String, Object> settings = Opts.map(cfg.get("settings"));
        Map<String, Object> stats = "ADXL".equalsIgnoreCase(m.sensorType())
            ? VibrationEngine.computeAdxlSetStats(m.rows(), settings)
            : VibrationEngine.computePiezoPacketStats(m.row("PIEZO"), settings);
        Object v = stats.get("srss_mms");
        return v instanceof Number n ? n.doubleValue() : 0.0;
    }

    /** 균등 간격 주파수 축 PSD를 0~fMax의 {@code bins}개 대역 평균으로 옮긴다(대역 안에 점이 없으면 중심 주파수 선형 보간). */
    static double[] toGrid(double[] freq, double[] dens, double fMax, int bins) {
        double[] out = new double[bins];
        double width = fMax / bins;
        int j = 0;
        for (int b = 0; b < bins; b++) {
            double lo = b * width;
            double hi = lo + width;
            while (j < freq.length && freq[j] < lo) j++;
            double sum = 0;
            int cnt = 0;
            int k = j;
            while (k < freq.length && freq[k] < hi) {
                sum += dens[k];
                cnt++;
                k++;
            }
            out[b] = cnt > 0 ? sum / cnt : interp(freq, dens, lo + width / 2.0);
        }
        return out;
    }

    private static double interp(double[] x, double[] y, double at) {
        if (at <= x[0]) return y[0];
        int n = x.length;
        if (at >= x[n - 1]) return y[n - 1];
        int lo = 0;
        int hi = n - 1;
        while (hi - lo > 1) {
            int mid = (lo + hi) >>> 1;
            if (x[mid] <= at) lo = mid;
            else hi = mid;
        }
        double t = (at - x[lo]) / (x[hi] - x[lo]);
        return y[lo] + t * (y[hi] - y[lo]);
    }
}
