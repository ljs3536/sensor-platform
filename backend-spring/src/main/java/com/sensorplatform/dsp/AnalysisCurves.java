package com.sensorplatform.dsp;

import com.sensorplatform.dsp.Packet.Wave;
import com.sensorplatform.dsp.SignalProc.FilterSpec;
import com.sensorplatform.dsp.SignalProc.Spectrum;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.ToDoubleFunction;

/**
 * 데이터 분석·수신 모니터용 진동 곡선(RAW/FFT/PSD/SRSS/gN), 속도 RMS 이력 (compute {@code app/analysis_curves.py} 이식).
 * <p>
 * 신호처리 순서·문구·자동 단위 선택·다운샘플링은 Python과 같다(골든 교차 테스트로 확인).
 * 패킷 목록은 화면 순서(0 = 최신), 평균 범위는 지금 패킷에서 과거로 채우고 모자라면 최근으로 보충한다.
 */
public final class AnalysisCurves {

    private AnalysisCurves() {}

    public static final double G0 = SignalProc.G0;
    public static final String SRSS_MISSING = "SRSS: 완전한 XYZ 데이터 없음";
    public static final List<String> PIEZO_RAW_UNITS = List.of("자동 (g/mg/µg)", "Count", "mV", "g", "mg", "µg");
    public static final List<String> PIEZO_FFT_UNITS = List.of("자동 (g RMS)", "Count Peak", "mV Peak", "g Peak", "g RMS", "mm/s RMS");
    public static final List<String> PIEZO_WINDOWS = List.of("Blackman", "Hann", "Hamming", "Rectangular");
    public static final List<String> ADXL_RAW_UNITS = List.of("자동 (g/mg/µg)", "Count", "g", "mg", "µg");
    public static final List<String> ADXL_FFT_UNITS = List.of("자동 (g RMS)", "Count Peak", "g Peak", "g RMS", "mm/s RMS");
    private static final double SQRT2 = Math.sqrt(2.0);

    /** 시간·주파수 축과 값. */
    record XY(double[] x, double[] y) {}

    // ---------------------------------------------------------------- 공통 헬퍼
    /** 필터 칸 → spectral_filter 인자. LPF auto면 lp_cutoff=null(전 대역 통과). */
    public static FilterSpec filterKwargs(Object filters, String kind) {
        Map<String, Object> f = Opts.map(filters);
        Map<String, Object> hpf = Py.truthy(f.get("HPF")) ? Opts.map(f.get("HPF")) : Opts.map(null);
        Map<String, Object> lpf = Py.truthy(f.get("LPF")) ? Opts.map(f.get("LPF")) : Opts.map(null);
        Map<String, Object> notch = Py.truthy(f.get("Notch")) ? Opts.map(f.get("Notch")) : Opts.map(null);
        String field = "RAW".equals(kind) ? "raw" : "fft";
        return new FilterSpec(
            Py.flag(hpf.get(field)),
            Py.num(hpf.get("freq"), 10.0),
            order(hpf.get("extra")),
            Py.flag(lpf.get(field)),
            Py.flag(lpf.get("auto")) ? null : Py.num(lpf.get("freq"), 3000.0),
            order(lpf.get("extra")),
            Py.flag(notch.get(field)),
            Py.num(notch.get("freq"), 975.0),
            Py.num(notch.get("extra"), 20.0));
    }

    private static int order(Object extra) {
        double v = Py.num(extra, 4);
        long n = (long) v;
        return (int) Math.max(1, Math.min(n, 1_000_000));
    }

    /** FFT 창 길이 N ('전체'/'0' → null). */
    static Integer windowN(Object value) {
        String text = (Py.truthy(value) ? Py.str(value) : "전체").strip();
        if (text.isEmpty() || text.equals("전체") || text.equals("0")) return null;
        long count = Py.intOfFloat(text);
        if (count < 2) throw new DspError("FFT Window N은 2 이상이어야 합니다");
        return (int) Math.min(count, Integer.MAX_VALUE);
    }

    static String windowName(Object value) {
        String name = (Py.truthy(value) ? Py.str(value) : "Blackman").strip();
        return SignalProc.FFT_WINDOWS.contains(name) ? name : "Blackman";
    }

    /** 자동 단위 (배율, 라벨). */
    record Scaled(double factor, String label) {}

    static Scaled scaledUnit(List<double[]> values, String suffix) {
        double maxval = 0.0;
        boolean any = false;
        for (double[] arr : values) {
            double m = Double.NEGATIVE_INFINITY;
            boolean has = false;
            for (double v : arr) {
                if (Double.isFinite(v)) {
                    has = true;
                    m = Math.max(m, Math.abs(v));
                }
            }
            if (has) {
                maxval = any ? Math.max(maxval, m) : m;
                any = true;
            }
        }
        if (maxval < 0.001) return new Scaled(1e6, "µg" + suffix);
        if (maxval < 1.0) return new Scaled(1e3, "mg" + suffix);
        return new Scaled(1.0, "g" + suffix);
    }

    static Mems.Correction correction(Map<String, Object> options) {
        Map<String, Object> adxl = Py.truthy(options.get("adxl")) ? Opts.map(options.get("adxl")) : Opts.map(null);
        return Mems.Correction.of(Mems.validate(adxl.get("correction")));
    }

    static Map<String, Object> correctionMap(Map<String, Object> options) {
        Map<String, Object> adxl = Py.truthy(options.get("adxl")) ? Opts.map(options.get("adxl")) : Opts.map(null);
        return Mems.validate(adxl.get("correction"));
    }

    static String windowCorrection(Map<String, Object> options, String sensor) {
        Map<String, Object> block = Opts.block(options, "PIEZO".equals(sensor) ? "piezo" : "adxl");
        return SignalProc.windowCorrectionMode(block.get("window_correction"));
    }

    static String factorText(List<String> labels) {
        List<String> unique = new ArrayList<>();
        for (String l : labels) {
            if (l != null && !l.isEmpty() && !unique.contains(l)) unique.add(l);
        }
        return unique.isEmpty() ? "보정계수: 데이터 대기" : String.join(" / ", unique);
    }

    static String[] piezoUnits(Map<String, Object> piezo) {
        Object r = piezo.get("raw_unit");
        Object f = piezo.get("fft_unit");
        return new String[] {
            PIEZO_RAW_UNITS.contains(r) ? (String) r : PIEZO_RAW_UNITS.get(0),
            PIEZO_FFT_UNITS.contains(f) ? (String) f : PIEZO_FFT_UNITS.get(0)};
    }

    static List<String> axesOf(String sensor) {
        return "PIEZO".equals(sensor) ? List.of("PIEZO") : List.of("X", "Y", "Z");
    }

    static String adxlFftMode(Map<String, Object> adxl) {
        Object u = adxl.get("fft_unit");
        return ADXL_FFT_UNITS.contains(u) ? (String) u : ADXL_FFT_UNITS.get(0);
    }

    // ---------------------------------------------------------------- 패킷 만들기
    /** 수신 모니터 프레임(HEX) 목록 → 패킷. */
    public static Packet packetFromFrames(String sensor, List<Map<String, Object>> frames, String receivedAt) {
        Packet packet = new Packet();
        packet.receivedAt = receivedAt;
        packet.ids = null;
        for (Map<String, Object> frame : frames) {
            Object ax = frame.get("axis");
            String axis = (Py.truthy(ax) ? Py.str(ax) : ("PIEZO".equals(sensor) ? "PIEZO" : "X")).strip().toUpperCase();
            if ("PIEZO".equals(sensor)) axis = "PIEZO";
            Object sr = frame.containsKey("sampleRateCode") ? frame.get("sampleRateCode") : frame.get("sample_rate");
            Object sc = frame.containsKey("sampleCount") ? frame.get("sampleCount") : frame.get("sample_count");
            Object hx = frame.containsKey("sensorDataHex") ? frame.get("sensorDataHex") : frame.get("sensor_data_hex");
            boolean newProto = !frame.containsKey("newProtocol") || Py.truthy(frame.get("newProtocol"));
            Decode.Vib v = Decode.decodeVibrationHex(sensor, Py.strOrEmpty(hx), sr, sc, newProto);
            packet.waves.put(axis, new Wave(v.samples(), v.fs(), receivedAt, null));
        }
        return packet;
    }

    /** DB packet 행(한 패킷 또는 X/Y/Z 한 세트) → 패킷. 시각은 X축(또는 첫 행) 수신 시각. */
    public static Packet packetFromRows(String sensor, List<Map<String, Object>> rows, Object no) {
        Packet packet = new Packet();
        packet.no = no;
        boolean piezo = "PIEZO".equals(sensor);
        for (Map<String, Object> r : rows) {
            Object ax = r.get("axis");
            String axis = piezo ? "PIEZO" : (Py.truthy(ax) ? Py.str(ax) : "X").strip().toUpperCase();
            Decode.Vib v = Decode.decodeVibrationHex(
                sensor, Py.strOrEmpty(r.get("sensor_data_hex")), r.get("sample_rate"), r.get("sample_count"),
                piezo ? Py.truthy(r.get("acq_status")) : true);
            String stamp = PyTime.iso(r.get("received_at"));
            Long id = r.get("id") == null ? null : ((Number) r.get("id")).longValue();
            packet.waves.put(axis, new Wave(v.samples(), v.fs(), stamp, id));
            packet.ids.add(id);
        }
        Wave first = packet.wave("X");
        if (first == null) first = packet.wave("PIEZO");
        if (first == null && !packet.waves.isEmpty()) first = packet.waves.values().iterator().next();
        if (first != null) packet.receivedAt = first.receivedAt();
        return packet;
    }

    // ---------------------------------------------------------------- 평균 범위
    record AvgWindow(List<Packet> chosen, long amount, String note) {}

    /** FFT 평균·PSD에 쓸 패킷 (chosen, 요청 개수, 안내 문구). 맨 앞은 늘 지금 패킷. */
    static AvgWindow avgWindow(List<Packet> packets, int index, Map<String, Object> options) {
        if (packets == null || packets.isEmpty()) return new AvgWindow(List.of(), 0, "");
        index = Math.max(0, Math.min(packets.size() - 1, index));
        if (!Py.flag(options.get("fft_avg"))) return new AvgWindow(List.of(packets.get(index)), 1, "");
        Object c = options.get("fft_avg_count");
        String choice = (Py.truthy(c) ? Py.str(c) : "16").strip();
        long amount = choice.equals("전체") ? packets.size() : Py.intOfFloat(choice);
        if (amount < 1) throw new DspError("FFT 평균 개수는 1 이상이어야 합니다");
        int fwdEnd = (int) Math.min(packets.size(), index + amount);
        List<Packet> forward = new ArrayList<>(packets.subList(index, fwdEnd));
        int start = (int) Math.max(0, index - (amount - forward.size()));
        List<Packet> backward = new ArrayList<>(packets.subList(start, index));
        String note = "";
        if (!backward.isEmpty()) {
            note = "목록 끝: 최근 쪽 " + backward.size() + "개 포함 (" + (start + 1) + "~" + (start + backward.size() + forward.size()) + "번)";
        }
        List<Packet> chosen = new ArrayList<>(forward);
        chosen.addAll(backward);
        return new AvgWindow(chosen, amount, note);
    }

    // ---------------------------------------------------------------- ADXL 단위 환산
    /** Count Peak → 최종 FFT 단위(자동은 g RMS까지). 감도 보정 + 주파수 보정 + mm/s 변환. */
    static Spectrum adxlConverted(double[] freq, double[] amp, Map<String, Object> options) {
        Map<String, Object> adxl = Opts.block(options, "adxl");
        String fftMode = adxlFftMode(adxl);
        double gPerLsb = Py.num(adxl.get("g_per_lsb"), Mems.DEFAULT_G_PER_LSB);
        double[] values = amp.clone();
        if (!fftMode.equals("Count Peak")) values = Np.times(values, gPerLsb);
        if (!fftMode.equals("Count Peak") && !fftMode.equals("g Peak")) values = Np.div(values, SQRT2);
        Spectrum shown = Mems.correctedFft(freq, values, correction(options), !fftMode.equals("Count Peak"));
        double[] sf = shown.freq();
        double[] sa = shown.amp();
        if (fftMode.equals("mm/s RMS")) {
            double[] vel = new double[sa.length];
            for (int i = 0; i < sa.length; i++) vel[i] = sf[i] > 0 ? sa[i] * G0 / (2.0 * Math.PI * sf[i]) : 0.0;
            sa = vel;
        }
        return new Spectrum(sf, sa);
    }

    // ---------------------------------------------------------------- FFT Linear Averaging
    /** 축별 평균 결과. ADXL은 표시 단위 환산 평균(dispF, conv)도 함께. */
    record AvgAxis(double[] freq, double[] amp, int accepted, double[] dispF, double[] conv) {}

    record Averaged(Map<String, AvgAxis> result, String status, String chip, String formula) {
        static final Averaged EMPTY = new Averaged(new LinkedHashMap<>(), "", "", "");
    }

    static Averaged average(String sensor, List<Packet> packets, int index, Map<String, Object> options) {
        if (!Py.flag(options.get("fft_avg"))) return Averaged.EMPTY;
        AvgWindow aw = avgWindow(packets, index, options);
        List<Packet> chosen = aw.chosen();
        Map<String, Object> piezo = Opts.block(options, "piezo");
        Map<String, Object> adxl = Opts.block(options, "adxl");
        Map<String, AvgAxis> result = new LinkedHashMap<>();
        List<String> messages = new ArrayList<>();
        List<String> chips = new ArrayList<>();
        for (String axis : axesOf(sensor)) {
            double[] refF = null;
            double refFs = 0;
            int refSize = 0;
            boolean hasRef = false;
            double[] summed = null;
            double[] summedConv = null;
            double[] dispF = null;
            int accepted = 0, skipped = 0, mismatch = 0, failed = 0, missing = 0;
            for (Packet packet : chosen) {
                Wave w = packet.wave(axis);
                if (w == null) {
                    skipped++;
                    missing++;
                    continue;
                }
                try {
                    double[] raw = w.raw();
                    double fs = w.fs();
                    if (raw.length < 2 || fs <= 0) throw new DspError("샘플 부족");
                    Spectrum sp;
                    double[] convF;
                    double[] convA;
                    if ("PIEZO".equals(sensor)) {
                        double[] src = SignalProc.spectralFilter(Np.minus(raw, Np.mean(raw)), fs, filterKwargs(piezo.get("filters"), "FFT"));
                        String window = PIEZO_WINDOWS.contains(piezo.get("window")) ? (String) piezo.get("window") : "Blackman";
                        sp = SignalProc.fftPeak(src, fs, window, windowN(piezo.get("window_n")), 8.6, windowCorrection(options, "PIEZO"));
                        convF = sp.freq();
                        convA = sp.amp();
                    } else {
                        double[] src = SignalProc.spectralFilter(raw, fs, filterKwargs(adxl.get("filters"), "FFT"));
                        Integer count = windowN(adxl.get("window_n"));
                        if (count != null && count > raw.length) throw new DspError("FFT Window N이 패킷 샘플 수보다 큼");
                        sp = SignalProc.fftPeak(src, fs, windowName(adxl.get("window")), count, Py.num(adxl.get("beta"), 8.6),
                            windowCorrection(options, "ADXL"));
                        Spectrum conv = adxlConverted(sp.freq(), sp.amp(), options);
                        convF = conv.freq();
                        convA = conv.amp();
                    }
                    if (refF == null) {
                        refF = sp.freq();
                        refFs = fs;
                        refSize = raw.length;
                        hasRef = true;
                        summed = new double[sp.amp().length];
                        summedConv = new double[convA.length];
                        dispF = convF;
                    }
                    if (refFs != fs || refSize != raw.length || sp.freq().length != refF.length
                        || !Np.arrayEqual(sp.freq(), refF) || !Np.arrayEqual(convF, dispF)) {
                        skipped++;
                        mismatch++;
                        continue;
                    }
                    for (int i = 0; i < summed.length; i++) summed[i] += sp.amp()[i];
                    for (int i = 0; i < summedConv.length; i++) summedConv[i] += convA[i];
                    accepted++;
                } catch (DspError | ArithmeticException ex) {
                    skipped++;
                    failed++;
                }
            }
            if (accepted > 0) {
                double[] avg = Np.div(summed, accepted);
                if ("ADXL".equals(sensor)) {
                    result.put(axis, new AvgAxis(refF, avg, accepted, dispF, Np.div(summedConv, accepted)));
                } else {
                    result.put(axis, new AvgAxis(refF, avg, accepted, null, null));
                }
            }
            StringBuilder note = new StringBuilder(axis + ": " + accepted + "/" + chosen.size() + "회");
            if (skipped > 0) {
                List<String> reasons = new ArrayList<>();
                if (mismatch > 0) {
                    String base = hasRef ? Py.g(refFs) + " Hz·" + refSize + "점" : "지금 패킷";
                    reasons.add("Fs·N이 기준(" + base + ")과 다름 " + mismatch);
                }
                if (failed > 0) reasons.add("디코드·창 N 오류 " + failed);
                if (missing > 0) reasons.add("축 없음 " + missing);
                note.append(" (제외 ").append(skipped).append(": ").append(String.join(", ", reasons)).append(")");
                chips.add(axis + " " + accepted + "/" + chosen.size()
                    + (mismatch > 0 ? ", Fs·N 다름 " + mismatch + " 제외" : ", " + skipped + " 제외"));
            }
            messages.add(note.toString());
        }
        String trailing = chosen.size() == aw.amount() ? ""
            : " | 목록 전체가 " + chosen.size() + "개라 요청 " + aw.amount() + "회 중 " + chosen.size() + "회 사용";
        if (!aw.note().isEmpty()) trailing += " | " + aw.note();
        List<String> ms = new ArrayList<>();
        for (Map.Entry<String, AvgAxis> e : result.entrySet()) ms.add(e.getKey() + " M=" + e.getValue().accepted());
        String formula = "Linear Averaging: A_avg(f_k) = [A₁(f_k)+...+Aₘ(f_k)]/M | M=실제 유효 패킷 수 | "
            + String.join(" / ", ms) + " | 각 패킷 필터·FFT·단위 환산·보정 완료 후 평균 (원본 변경 없음)";
        String chip = chips.isEmpty() ? "FFT 평균 " + chosen.size() + "개" : "FFT 평균 " + String.join(" · ", chips);
        return new Averaged(result, String.join(" | ", messages) + trailing, chip, formula);
    }

    // ---------------------------------------------------------------- PIEZO 곡선
    static Map<String, Object> piezoCurves(Packet packet, Averaged averaged, Map<String, Object> options) {
        Map<String, Object> piezo = Opts.block(options, "piezo");
        Wave w = packet.wave("PIEZO");
        if (w == null || w.raw().length < 2 || w.fs() <= 0) throw new DspError("PIEZO 샘플이 부족합니다");
        double[] raw = w.raw();
        double fs = w.fs();
        double vmax = Py.num(piezo.get("vmax"), 3.89);
        double amax = Py.num(piezo.get("amax"), 4096);
        double sens = Py.num(piezo.get("sensitivity"), 100);
        for (double x : new double[] {vmax, amax, sens}) {
            if (!(Double.isFinite(x) && x > 0)) throw new DspError("Vmax/Amax/센서 감도는 유효한 양수여야 합니다");
        }
        double scale = 1000.0 * vmax / amax;
        double[] centered = Np.minus(raw, Np.mean(raw));
        double[] filtered = SignalProc.spectralFilter(centered, fs, filterKwargs(piezo.get("filters"), "RAW"));
        double[] fftSrc = SignalProc.spectralFilter(centered, fs, filterKwargs(piezo.get("filters"), "FFT"));
        String window = PIEZO_WINDOWS.contains(piezo.get("window")) ? (String) piezo.get("window") : "Blackman";
        Integer count = windowN(piezo.get("window_n"));
        if (count != null && count > raw.length) throw new DspError("Window N=" + count + " > 실제 샘플 " + raw.length);
        String corrMode = windowCorrection(options, "PIEZO");
        Spectrum sp = SignalProc.fftPeak(fftSrc, fs, window, count, 8.6, corrMode);
        double[] freq = sp.freq();
        double[] peak = sp.amp();
        String factor = SignalProc.windowCorrectionLabel(SignalProc.fftWindow(count != null ? count : raw.length, window), corrMode);
        AvgAxis av = averaged.result().get("PIEZO");
        if (av != null) {
            freq = av.freq();
            peak = av.amp();
        }
        String[] units = piezoUnits(piezo);
        String rawMode = units[0];
        String fftMode = units[1];
        double gPerCount = scale / sens;
        double total = Np.std(Np.times(raw, gPerCount));
        double rawFactor;
        String rawUnit;
        String rawText;
        if (rawMode.startsWith("자동")) {
            Scaled su = scaledUnit(List.of(Np.times(filtered, gPerCount)), "");
            rawFactor = su.factor() * gPerCount;
            rawUnit = su.label();
            rawText = "(C−mean)×K/감도 ×" + Py.g(rawFactor / gPerCount) + " [" + rawUnit + "]";
        } else {
            switch (rawMode) {
                case "Count" -> { rawFactor = 1.0; rawUnit = "Count"; rawText = "C−mean"; }
                case "mV" -> { rawFactor = scale; rawUnit = "mV"; rawText = "(C−mean)×K"; }
                case "g" -> { rawFactor = gPerCount; rawUnit = "g"; rawText = "(C−mean)×K/감도"; }
                case "mg" -> { rawFactor = gPerCount * 1e3; rawUnit = "mg"; rawText = "(C−mean)×K/감도×1000"; }
                default -> { rawFactor = gPerCount * 1e6; rawUnit = "µg"; rawText = "(C−mean)×K/감도×1e6"; }
            }
        }
        double[] grms = new double[peak.length];
        for (int i = 0; i < peak.length; i++) grms[i] = peak[i] * gPerCount / SQRT2;
        double[] spectrum;
        String fftLabel;
        String fftText;
        if (fftMode.startsWith("자동")) {
            Scaled su = scaledUnit(List.of(Arrays.copyOfRange(grms, Math.min(1, grms.length), grms.length)), " RMS");
            spectrum = Np.times(grms, su.factor());
            fftLabel = su.label();
            fftText = "Count Peak×K/(감도×√2) ×" + Py.g(su.factor()) + " [" + fftLabel + "]";
        } else if (fftMode.equals("mm/s RMS")) {
            spectrum = new double[grms.length];
            for (int i = 0; i < grms.length; i++) spectrum[i] = freq[i] > 0 ? grms[i] * G0 / (2 * Math.PI * freq[i]) : 0.0;
            fftLabel = "mm/s RMS";
            fftText = "g RMS×9806.65/(2πf), f>0";
        } else {
            double unitScale;
            switch (fftMode) {
                case "Count Peak" -> { unitScale = 1.0; fftLabel = "Count Peak"; fftText = "Count Peak"; }
                case "mV Peak" -> { unitScale = scale; fftLabel = "mV Peak"; fftText = "Count Peak×K"; }
                case "g Peak" -> { unitScale = gPerCount; fftLabel = "g Peak"; fftText = "Count Peak×K/감도"; }
                default -> { unitScale = gPerCount / SQRT2; fftLabel = "g RMS"; fftText = "Count Peak×K/(감도×√2)"; }
            }
            spectrum = Np.times(peak, unitScale);
        }
        String detail = "K=1000×" + Py.g(vmax) + "/" + Py.g(amax) + "=" + Py.g(scale, 6) + " mV/Count | 전체 AC g RMS=" + Py.g(total, 6)
            + " | RAW=" + rawText + " | FFT=" + fftText
            + (rawMode.startsWith("자동") || fftMode.startsWith("자동") ? " | 자동: 최댓값 1 미만 mg, 0.001 미만 µg" : "");
        String peakNote = "";
        if (spectrum.length > 1) {
            int at = Np.argmax(spectrum, 1);
            peakNote = " | peak " + Py.f(freq[at], 2) + " Hz / " + Py.g(spectrum[at], 6) + " " + fftLabel;
        }
        double[] tMs = new double[raw.length];
        for (int i = 0; i < raw.length; i++) tMs[i] = i / fs * 1000.0;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("kind", "waveform");
        out.put("sensorType", "PIEZO");
        out.put("x_label", "Time (ms)");
        out.put("y_label", "PIEZO " + rawUnit);
        out.put("fft_x_label", "Frequency (kHz)");
        out.put("fft_label", fftLabel);
        Map<String, XY> series = new LinkedHashMap<>();
        series.put("PIEZO", new XY(tMs, Np.times(filtered, rawFactor)));
        Map<String, XY> fft = new LinkedHashMap<>();
        fft.put("PIEZO", new XY(Np.div(freq, 1000.0), spectrum));
        out.put("_series", series);
        out.put("_fft", fft);
        out.put("info", "PIEZO N=" + raw.length + " Fs=" + Py.g(fs) + " Vmax=" + Py.g(vmax) + " Amax=" + Py.g(amax)
            + " 감도=" + Py.g(sens) + " mV/g" + peakNote);
        out.put("formula", detail + " | " + filterText(piezo.get("filters")) + " | FFT Window=" + window + " N="
            + (count != null ? String.valueOf(count) : "전체") + " 보정=" + corrMode + " | 미리보기 전용, 원본 유지");
        out.put("rotation", "");
        out.put("window_correction", corrMode);
        out.put("window_factor", factor);
        return out;
    }

    static String filterText(Object filters) {
        List<String> active = new ArrayList<>();
        for (Map.Entry<String, Object> e : Opts.map(filters).entrySet()) {
            String name = e.getKey();
            if (!(e.getValue() instanceof Map<?, ?>)) continue;
            Map<String, Object> spec = Opts.map(e.getValue());
            if (!(Py.flag(spec.get("raw")) || Py.flag(spec.get("fft")))) continue;
            List<String> marks = new ArrayList<>();
            if (Py.flag(spec.get("raw"))) marks.add("RAW");
            if (Py.flag(spec.get("fft"))) marks.add("FFT");
            String label;
            if (name.equals("LPF") && Py.flag(spec.get("auto"))) {
                label = "LPF(자동 Fs/2→우회)";
            } else if (name.equals("Notch")) {
                label = "Notch " + Py.g(Py.num(spec.get("freq"), 975)) + "Hz±" + Py.g(Py.num(spec.get("extra"), 20));
            } else {
                label = name + " " + Py.g(Py.num(spec.get("freq"), 0)) + "Hz/" + (long) Py.num(spec.get("extra"), 4) + "차";
            }
            active.add(label + " " + String.join("+", marks));
        }
        return "필터=" + (active.isEmpty() ? "OFF" : String.join(", ", active));
    }

    // ---------------------------------------------------------------- ADXL 곡선
    /** SRSS·한계 수평선용 주파수 샘플 (최대 limit점). */
    static List<List<Double>> lineSamples(double[] freqKhz, double level) {
        int limit = 256;
        List<Double> fs = new ArrayList<>();
        List<Double> ys = new ArrayList<>();
        if (freqKhz.length == 0 || !Double.isFinite(level)) return List.of(fs, ys);
        int step = Math.max(1, (int) Math.ceil(freqKhz.length / (double) limit));
        int last = -1;
        for (int i = 0; i < freqKhz.length; i += step) {
            fs.add(freqKhz[i]);
            last = i;
        }
        if (last != freqKhz.length - 1) fs.add(freqKhz[freqKhz.length - 1]);
        for (int i = 0; i < fs.size(); i++) ys.add(level);
        return List.of(fs, ys);
    }

    record SrssLevels(List<Double> levels, double[] lineFreq, int searched, boolean averaging) {}

    /** 패킷별 SRSS 스칼라 (평균은 스칼라 평균). */
    static SrssLevels srssFromPackets(List<Packet> packets, int index, Map<String, Object> options) {
        Map<String, Object> adxl = Opts.block(options, "adxl");
        String fftMode = adxlFftMode(adxl);
        String window = windowName(adxl.get("window"));
        double beta = Py.num(adxl.get("beta"), 8.6);
        Integer count = windowN(adxl.get("window_n"));
        Mems.Correction corr = correction(options);
        String srssMode = windowCorrection(options, "ADXL");
        double gPerLsb = Py.num(adxl.get("g_per_lsb"), Mems.DEFAULT_G_PER_LSB);
        if (packets.isEmpty()) return new SrssLevels(List.of(), null, 0, false);
        List<Packet> chosen = avgWindow(packets, index, options).chosen();
        List<Double> levels = new ArrayList<>();
        double[] refSig = null;
        double[] lineFreq = null;
        for (Packet packet : chosen) {
            try {
                if (!packet.hasXyz()) continue;
                double[] powers = new double[3];
                double[] signature = null;
                double[] currentF = null;
                int ai = 0;
                for (String axis : List.of("X", "Y", "Z")) {
                    Wave w = packet.wave(axis);
                    double[] raw = w.raw();
                    double fs = w.fs();
                    int nn = count == null ? raw.length : count;
                    if (nn < 2 || nn > raw.length || fs <= 0) throw new DspError("SRSS N");
                    double[] sig = {fs, raw.length, nn};
                    if (signature != null && !Arrays.equals(sig, signature)) throw new DspError("SRSS XYZ mismatch");
                    signature = sig;
                    double[] src = SignalProc.spectralFilter(raw, fs, filterKwargs(adxl.get("filters"), "FFT"));
                    Spectrum pk = SignalProc.fftPeak(src, fs, window, count, beta);
                    Spectrum c = Mems.correctedFft(pk.freq(), Np.times(pk.amp(), fftMode.equals("Count Peak") ? 1.0 : gPerLsb), corr,
                        !fftMode.equals("Count Peak"));
                    if (currentF != null && (c.freq().length != currentF.length || !Np.arrayEqual(c.freq(), currentF))) {
                        throw new DspError("SRSS bins");
                    }
                    currentF = c.freq();
                    double[] cp = c.amp();
                    if (fftMode.equals("mm/s RMS")) {
                        double[] vel = new double[cp.length];
                        for (int i = 0; i < cp.length; i++) vel[i] = currentF[i] > 0 ? cp[i] * G0 / (2.0 * Math.PI * currentF[i]) : 0.0;
                        cp = vel;
                    }
                    double[] aw = SignalProc.fftWindow(nn, window, beta);
                    double r = SignalProc.srssWindowRatio(aw, srssMode);
                    powers[ai++] = SignalProc.srssAxisPower(cp, nn, aw) * (r * r);
                }
                if (refSig != null && !Arrays.equals(signature, refSig)) continue;
                refSig = signature;
                lineFreq = currentF;
                levels.add(Math.sqrt(Np.sum(powers)));
            } catch (DspError | ArithmeticException ex) {
                // 그 패킷만 SRSS에서 뺀다
            }
        }
        return new SrssLevels(levels, lineFreq, chosen.size(), Py.flag(options.get("fft_avg")));
    }

    static Map<String, Object> srssMissing(String text) {
        return Opts.of("ok", false, "text", text, "unit", "", "level", null, "f", List.of(), "y", List.of());
    }

    static Map<String, Object> adxlSrss(List<Packet> packets, int index, Map<String, Object> options, String fftMode,
                                        double autoGain, String fftLabel) {
        SrssLevels s;
        try {
            s = srssFromPackets(packets, index, options);
        } catch (DspError | ArithmeticException ex) {
            s = new SrssLevels(List.of(), null, 0, false);
        }
        if (s.levels().isEmpty() || s.lineFreq() == null || s.lineFreq().length == 0) return srssMissing(SRSS_MISSING);
        double[] lv = new double[s.levels().size()];
        for (int i = 0; i < lv.length; i++) lv[i] = s.levels().get(i);
        double level = Np.mean(lv);
        String unit;
        if (fftMode.startsWith("자동")) {
            level *= autoGain;
            unit = fftLabel;
        } else if (fftMode.equals("Count Peak")) {
            unit = "Count RMS";
        } else if (fftMode.equals("mm/s RMS")) {
            unit = "mm/s RMS";
        } else {
            unit = "g RMS";
        }
        if (!Double.isFinite(level)) return srssMissing(SRSS_MISSING);
        String text = "SRSS = " + Py.g(level, 6) + " " + unit;
        if (s.averaging()) text += " | 평균 " + s.levels().size() + "/" + s.searched() + "회";
        text += " | SRSS " + SignalProc.srssModeText(windowCorrection(options, "ADXL"));
        List<List<Double>> line = lineSamples(Np.div(s.lineFreq(), 1000.0), level);
        return Opts.of("ok", true, "text", text, "unit", unit, "level", level, "f", line.get(0), "y", line.get(1));
    }

    static Map<String, Object> adxlCurves(Packet packet, Averaged averaged, Map<String, Object> options, List<Packet> packets,
                                          int index, String device, ToDoubleFunction<String> limitFor) {
        Map<String, Object> adxl = Opts.block(options, "adxl");
        double gPerLsb = Py.num(adxl.get("g_per_lsb"), Mems.DEFAULT_G_PER_LSB);
        if (!(0 < gPerLsb && gPerLsb <= 10)) throw new DspError("1 LSB당 g는 0보다 크고 10 이하여야 합니다");
        double lsb = 1.0 / gPerLsb;
        Map<String, Object> corrMap = correctionMap(options);
        Object ru = adxl.get("raw_unit");
        String rawMode = ADXL_RAW_UNITS.contains(ru) ? (String) ru : ADXL_RAW_UNITS.get(0);
        String fftMode = adxlFftMode(adxl);
        String window = windowName(adxl.get("window"));
        double beta = Py.num(adxl.get("beta"), 8.6);
        Integer count = windowN(adxl.get("window_n"));
        String corrMode = windowCorrection(options, "ADXL");
        Map<String, Object> enabled = Py.truthy(adxl.get("axes")) ? Opts.map(adxl.get("axes")) : Opts.map(null);
        List<String> factorLabels = new ArrayList<>();
        List<String> summaries = new ArrayList<>();
        Map<String, Spectrum> spectra = new LinkedHashMap<>();
        List<Object[]> raws = new ArrayList<>();
        List<Object[]> ffts = new ArrayList<>();
        for (String axis : List.of("X", "Y", "Z")) {
            Wave w = packet.wave(axis);
            if (w == null || !Py.flag(enabled.get(axis), true)) continue;
            double[] raw = w.raw();
            double fs = w.fs();
            if (raw.length < 2 || fs <= 0) throw new DspError("ADXL " + axis + " 샘플이 부족합니다");
            if (count != null && count > raw.length) throw new DspError("Window N=" + count + " > 실제 샘플 " + raw.length);
            double[] wave = SignalProc.spectralFilter(raw, fs, filterKwargs(adxl.get("filters"), "RAW"));
            double[] src = SignalProc.spectralFilter(raw, fs, filterKwargs(adxl.get("filters"), "FFT"));
            Spectrum sp = SignalProc.fftPeak(src, fs, window, count, beta, corrMode);
            factorLabels.add(SignalProc.windowCorrectionLabel(SignalProc.fftWindow(count != null ? count : raw.length, window, beta), corrMode));
            double[] freq = sp.freq();
            double[] amp = sp.amp();
            AvgAxis av = averaged.result().get(axis);
            if (av != null) {
                freq = av.freq();
                amp = av.amp();
            }
            spectra.put(axis, new Spectrum(freq, amp));
            summaries.add(axis + " AC g RMS=" + Py.g(Np.std(Np.div(raw, lsb)), 6));
            raws.add(new Object[] {axis, wave, fs});
            ffts.add(new Object[] {axis, freq, amp});
        }
        double rawScale;
        String rawLabel;
        if (rawMode.startsWith("자동")) {
            List<double[]> vs = new ArrayList<>();
            for (Object[] r : raws) vs.add(Np.div((double[]) r[1], lsb));
            Scaled su = scaledUnit(vs, "");
            rawScale = su.factor() / lsb;
            rawLabel = su.label();
        } else {
            switch (rawMode) {
                case "Count" -> { rawScale = 1.0; rawLabel = "Count"; }
                case "g" -> { rawScale = 1.0 / lsb; rawLabel = "g"; }
                case "mg" -> { rawScale = 1000.0 / lsb; rawLabel = "mg"; }
                default -> { rawScale = 1e6 / lsb; rawLabel = "µg"; }
            }
        }
        String fftLabel;
        double autoGain;
        if (fftMode.startsWith("자동")) {
            List<double[]> vs = new ArrayList<>();
            for (Object[] f : ffts) vs.add(Np.div(Np.div((double[]) f[2], lsb), SQRT2));
            Scaled su = scaledUnit(vs, " RMS");
            fftLabel = su.label();
            autoGain = su.factor();
        } else {
            fftLabel = fftMode;
            autoGain = 1.0;
        }
        Map<String, XY> series = new LinkedHashMap<>();
        Map<String, XY> fft = new LinkedHashMap<>();
        List<String> peaks = new ArrayList<>();
        for (Object[] r : raws) {
            double[] wave = (double[]) r[1];
            double fs = (Double) r[2];
            double[] t = new double[wave.length];
            for (int i = 0; i < wave.length; i++) t[i] = i / fs * 1000.0;
            series.put((String) r[0], new XY(t, Np.times(wave, rawScale)));
        }
        for (Object[] f : ffts) {
            String axis = (String) f[0];
            double[] shownF;
            double[] shownA;
            AvgAxis av = averaged.result().get(axis);
            if (av != null && av.conv() != null) {
                shownF = av.dispF();
                shownA = av.conv();
            } else {
                Spectrum c = adxlConverted((double[]) f[1], (double[]) f[2], options);
                shownF = c.freq();
                shownA = c.amp();
            }
            shownA = Np.times(shownA, autoGain);
            fft.put(axis, new XY(Np.div(shownF, 1000.0), shownA));
            if (shownA.length > 1) {
                int at = Np.argmax(shownA, 1);
                peaks.add(axis + " " + Py.f(shownF[at], 2) + " Hz / " + Py.g(shownA[at], 6) + " " + fftLabel);
            }
        }
        boolean freqOn = (Boolean) corrMap.get("frequency_enabled");
        String formula = "RAW " + rawLabel + " | FFT " + fftLabel + " | 1 LSB=" + Py.g(gPerLsb, 8) + " g | Window=" + window + " N="
            + (count != null ? String.valueOf(count) : "전체")
            + ("Kaiser".equals(window) ? " β=" + Py.g(beta) : "")
            + " | FFT Window 보정=" + corrMode + " | " + filterText(adxl.get("filters")) + " | "
            + "주파수 보정=" + (freqOn ? "ON ÷" + Py.g((Double) corrMap.get("frequency_divisor")) : "OFF") + " "
            + "감도 보정=" + ((Boolean) corrMap.get("sensitivity_enabled") ? "ON" : "OFF") + " | AC g RMS=std(Count/LSB) | "
            + (fftMode.equals("mm/s RMS") ? "속도 RMS[mm/s]=보정 g RMS×9806.65/(2πf), f>0. RAW는 가속도 유지 | " : "")
            + "미리보기 전용";
        String rotation = rotation(spectra, options);
        Map<String, Object> srss = Py.flag(enabled.get("SRSS"), true)
            ? adxlSrss(packets == null || packets.isEmpty() ? List.of(packet) : packets, index, options, fftMode, autoGain, fftLabel)
            : srssMissing("SRSS 표시 꺼짐");
        Map<String, Object> gn = Opts.of("ok", false, "f", List.of(), "y", List.of());
        if (Py.flag(enabled.get("gN"), true)) {
            List<double[]> rows = new ArrayList<>();
            double[] gnHz = null;
            List<Packet> chosen = (Py.flag(options.get("fft_avg")) && packets != null && !packets.isEmpty())
                ? avgWindow(packets, index, options).chosen() : List.of(packet);
            for (Packet item : chosen) {
                if (!item.hasXyz()) continue;
                try {
                    List<double[]> pieces = new ArrayList<>();
                    double[] base = null;
                    for (String name : List.of("X", "Y", "Z")) {
                        Wave w = item.wave(name);
                        Spectrum sp = SignalProc.fftPeak(
                            SignalProc.spectralFilter(w.raw(), w.fs(), filterKwargs(adxl.get("filters"), "FFT")),
                            w.fs(), window, count, beta, corrMode);
                        Spectrum c = adxlConverted(sp.freq(), sp.amp(), options);
                        if (base == null) base = c.freq();
                        else if (!Np.arrayEqual(base, c.freq())) throw new DspError("gN bins");
                        pieces.add(c.amp());
                    }
                    double[] row = new double[pieces.get(0).length];
                    for (int i = 0; i < row.length; i++) {
                        double a = pieces.get(0)[i];
                        double b = pieces.get(1)[i];
                        double c = pieces.get(2)[i];
                        row[i] = Math.sqrt(a * a + b * b + c * c);
                    }
                    rows.add(row);
                    gnHz = base;
                } catch (DspError | ArithmeticException | ArrayIndexOutOfBoundsException ex) {
                    // 그 패킷만 gN에서 뺀다
                }
            }
            if (!rows.isEmpty() && gnHz != null) {
                double[] mean = new double[rows.get(0).length];
                for (double[] r : rows) for (int i = 0; i < mean.length; i++) mean[i] += r[i];
                for (int i = 0; i < mean.length; i++) mean[i] = mean[i] / rows.size() * autoGain;
                gn = Opts.of("ok", true, "_f", Np.div(gnHz, 1000.0), "_y", mean,
                    "text", "XYZ 합성 gN = √(X²+Y²+Z²)" + (rows.size() > 1 ? " | 평균 " + rows.size() + "개" : ""));
            }
        }
        Map<String, Object> srssLimit = Opts.of("ok", false, "f", List.of(), "y", List.of(), "value", null, "text", "", "device", device);
        double limitValue = limitFor.applyAsDouble(device);
        srssLimit.put("value", limitValue);
        if (fftMode.equals("mm/s RMS") && !fft.isEmpty()) {
            double[] freqKhz = fft.values().iterator().next().x();
            List<List<Double>> line = lineSamples(freqKhz, limitValue);
            srssLimit.put("ok", true);
            srssLimit.put("text", "SRSS 한계 " + Py.g(limitValue, 6) + " mm/s RMS");
            srssLimit.put("f", line.get(0));
            srssLimit.put("y", line.get(1));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("kind", "waveform");
        out.put("sensorType", "ADXL");
        out.put("x_label", "Time (ms)");
        out.put("y_label", "ADXL " + rawLabel);
        out.put("fft_x_label", "Frequency (kHz)");
        out.put("fft_label", fftLabel);
        out.put("_series", series);
        out.put("_fft", fft);
        out.put("srss", srss);
        out.put("gn", gn);
        out.put("srss_limit", srssLimit);
        List<String> info = new ArrayList<>(summaries);
        info.addAll(peaks);
        out.put("info", summaries.isEmpty() ? "표시할 축 없음" : String.join(" | ", info));
        out.put("formula", formula);
        out.put("rotation", rotation);
        out.put("window_correction", corrMode);
        out.put("window_factor", factorText(factorLabels));
        return out;
    }

    static String rotation(Map<String, Spectrum> spectra, Map<String, Object> options) {
        Map<String, Object> adxl = Opts.block(options, "adxl");
        Object ra = adxl.get("rot_axis");
        String axis = Py.truthy(ra) ? Py.str(ra) : "X";
        Spectrum data = spectra.get(axis);
        if (data == null) return axis + " 축 FFT 데이터가 없습니다";
        double rpm = Py.num(adxl.get("rpm"), 1800);
        if (rpm <= 0) return "RPM은 양수여야 합니다";
        List<SignalProc.RotCandidate> candidates;
        try {
            candidates = SignalProc.rotatingCandidates(data.freq(), data.amp(), rpm);
        } catch (RuntimeException ex) {
            return "회전부품 추정 오류: " + ex.getMessage();
        }
        Object rt = adxl.get("rot_type");
        String kind = Py.truthy(rt) ? Py.str(rt) : "미지정";
        if (candidates.isEmpty()) return "[" + kind + " / " + axis + " / " + Py.g(rpm) + " RPM] 일치하는 후보가 없습니다";
        List<String> parts = new ArrayList<>();
        for (SignalProc.RotCandidate c : candidates) {
            parts.add(c.count() + "개 (" + Py.f(c.baseHz(), 2) + " Hz, 일치 " + c.matched() + "개, 점수 " + Py.f(c.score(), 3) + ")");
        }
        return "[" + kind + " / " + axis + " / " + Py.g(rpm) + " RPM] 후보: " + String.join(" | ", parts)
            + " ※ 차수 일치 후보이며 부품 수 확정이 아닙니다";
    }

    // ---------------------------------------------------------------- PSD (Welch)
    /** PSD 설정 (segment null = 전체). */
    public record PsdSettings(Integer segment, String segmentText, double overlap, int target, String targetText) {}

    public static PsdSettings psdSettings(Map<String, Object> options) {
        Map<String, Object> psd = Py.truthy(options.get("psd")) ? Opts.map(options.get("psd")) : Opts.map(null);
        Object st = psd.get("segment");
        String segText = (Py.truthy(st) ? Py.str(st) : "전체").strip();
        if (!SignalProc.PSD_SEGMENTS.contains(segText)) {
            throw new DspError("PSD 구간 N은 " + String.join(", ", SignalProc.PSD_SEGMENTS) + " 중 하나여야 합니다.");
        }
        double overlap = Py.num(psd.get("overlap"), 50);
        if (!(0 <= overlap && overlap < 100)) throw new DspError("Overlap은 0 이상 100 미만이어야 합니다.");
        Object targetRaw = psd.get("target") != null ? psd.get("target") : 30;
        long target;
        try {
            target = Py.intOfFloat(targetRaw);
        } catch (DspError ex) {
            throw new DspError("PSD 평균 목표 구간에는 1 이상의 정수를 입력해 주세요.");
        }
        if (target < 1) throw new DspError("PSD 평균 목표 구간에는 1 이상의 정수를 입력해 주세요.");
        int t = (int) Math.min(target, Integer.MAX_VALUE);
        return new PsdSettings(segText.equals("전체") ? null : Integer.valueOf(segText), segText, overlap, t, String.valueOf(target));
    }

    static String baseUnit(String sensor, Map<String, Object> options) {
        String unit;
        if ("PIEZO".equals(sensor)) {
            unit = piezoUnits(Opts.block(options, "piezo"))[1];
            if (unit.equals("mV Peak")) unit = "mV";
        } else {
            unit = adxlFftMode(Opts.block(options, "adxl"));
        }
        if (unit.equals("Count") || unit.equals("Count Peak")) return "Count";
        if (unit.equals("mV")) return "mV";
        if (unit.equals("mm/s RMS")) return "mm/s";
        return "g";
    }

    record WindowBeta(String name, double beta) {}

    static WindowBeta psdWindow(String sensor, Map<String, Object> options) {
        if ("PIEZO".equals(sensor)) {
            Object name = Opts.block(options, "piezo").get("window");
            return new WindowBeta(PIEZO_WINDOWS.contains(name) ? (String) name : "Blackman", 8.6);
        }
        Map<String, Object> adxl = Opts.block(options, "adxl");
        return new WindowBeta(windowName(adxl.get("window")), Py.num(adxl.get("beta"), 8.6));
    }

    /** 축 하나의 PSD 결과. */
    public record AxisPsd(double[] freq, double[] density, int used, double fs, int size) {}

    /** 축 하나의 PSD(unit²/Hz). */
    public static AxisPsd axisPsd(String sensor, Wave w, Map<String, Object> options, PsdSettings settings, String unit, Integer maxSegments) {
        double[] raw = w.raw();
        double fs = w.fs();
        if (raw.length < 2 || fs <= 0) throw new DspError("샘플 부족");
        Map<String, Object> block = Opts.block(options, "PIEZO".equals(sensor) ? "piezo" : "adxl");
        WindowBeta wb = psdWindow(sensor, options);
        double[] src = SignalProc.spectralFilter(Np.minus(raw, Np.mean(raw)), fs, filterKwargs(block.get("filters"), "FFT"));
        SignalProc.Psd psd = SignalProc.welchPacketPsd(src, fs, wb.name(), settings.segment(), settings.overlap(), wb.beta(), maxSegments);
        double[] freq = psd.freq();
        double[] power = psd.power();
        if ("PIEZO".equals(sensor)) {
            if (!unit.equals("Count")) {
                double scale = 1000.0 * Py.num(block.get("vmax"), 3.89) / Py.num(block.get("amax"), 4096);
                if (!unit.equals("mV")) scale /= Py.num(block.get("sensitivity"), 100);
                if (!Double.isFinite(scale) || scale <= 0) throw new DspError("PIEZO 환산 설정 오류");
                power = Np.times(power, scale * scale);
            }
        } else {
            if (!unit.equals("Count")) {
                double scale = Py.num(block.get("g_per_lsb"), Mems.DEFAULT_G_PER_LSB);
                if (!Double.isFinite(scale) || !(0 < scale && scale <= 10)) throw new DspError("MEMS 환산 설정 오류");
                power = Np.times(power, scale * scale);
            }
            Mems.Correction config = correction(options);
            Spectrum c = Mems.correctedFft(freq, Np.sqrt(power), config, !unit.equals("Count"));
            freq = c.freq();
            power = Np.square(c.amp());
            if (config.frequencyEnabled()) power = Np.times(power, config.frequencyDivisor());
        }
        if (unit.equals("mm/s")) {
            double[] vel = new double[power.length];
            for (int i = 0; i < power.length; i++) {
                if (freq[i] > 0) {
                    double k = G0 / (2 * Math.PI * freq[i]);
                    vel[i] = power[i] * (k * k);
                }
            }
            power = vel;
        }
        return new AxisPsd(freq, power, psd.used(), fs, raw.length);
    }

    /** 균일 간격 PSD 밀도의 전체 RMS √(ΣP·Δf). */
    static Double rms(double[] freq, double[] density) {
        if (freq.length < 2) return null;
        return Math.sqrt(Math.max(0.0, Np.sum(density) * (freq[1] - freq[0])));
    }

    /** 평균 범위 패킷의 Welch PSD를 목표 구간 수까지 누적 평균(구간 수 가중). */
    static Map<String, Object> packetPsd(String sensor, List<Packet> packets, int index, Map<String, Object> options, String device,
                                         ToDoubleFunction<String> limitFor) {
        PsdSettings settings = psdSettings(options);
        AvgWindow aw = avgWindow(packets, index, options);
        List<Packet> chosen = aw.chosen();
        if (chosen.isEmpty()) throw new DspError("PSD를 계산할 패킷이 없습니다");
        List<String> axes = axesOf(sensor);
        String unit = baseUnit(sensor, options);
        WindowBeta wb = psdWindow(sensor, options);
        int target = settings.target();
        Map<String, double[]> refs = new LinkedHashMap<>();
        for (String axis : axes) {
            Wave w = chosen.get(0).wave(axis);
            if (w != null) {
                refs.put(axis, new double[] {w.fs(), w.raw().length});
                if (settings.segment() != null && settings.segment() > w.raw().length) {
                    throw new DspError("PSD 구간 N=" + settings.segment() + " > " + axis + " 샘플 수 " + w.raw().length);
                }
            }
        }
        Map<String, double[][]> sums = new LinkedHashMap<>();
        Map<String, Integer> counts = new LinkedHashMap<>();
        Map<String, Integer> segments = new LinkedHashMap<>();
        for (Packet packet : chosen) {
            for (String axis : axes) {
                Wave w = packet.wave(axis);
                if (w == null) continue;
                int remaining = target - segments.getOrDefault(axis, 0);
                if (remaining <= 0) continue;
                AxisPsd ap;
                try {
                    ap = axisPsd(sensor, w, options, settings, unit, remaining);
                } catch (DspError | ArithmeticException ex) {
                    continue;
                }
                if (!refs.containsKey(axis)) refs.put(axis, new double[] {ap.fs(), ap.size()});
                double[] ref = refs.get(axis);
                if (ref[0] != ap.fs() || ref[1] != ap.size()) continue;
                if (!sums.containsKey(axis)) {
                    sums.put(axis, new double[][] {ap.freq().clone(), new double[ap.density().length]});
                    counts.put(axis, 0);
                    segments.put(axis, 0);
                }
                if (!Np.arrayEqual(ap.freq(), sums.get(axis)[0])) continue;
                double[] acc = sums.get(axis)[1];
                for (int i = 0; i < acc.length; i++) acc[i] += ap.density()[i] * ap.used();
                counts.put(axis, counts.get(axis) + 1);
                segments.put(axis, segments.get(axis) + ap.used());
            }
        }
        Map<String, Object> enabled = "ADXL".equals(sensor)
            ? (Py.truthy(Opts.block(options, "adxl").get("axes")) ? Opts.map(Opts.block(options, "adxl").get("axes")) : Opts.map(null))
            : Opts.map(null);
        Map<String, XY> fft = new LinkedHashMap<>();
        Map<String, Object> axisRms = new LinkedHashMap<>();
        List<String> details = new ArrayList<>();
        for (Map.Entry<String, double[][]> e : sums.entrySet()) {
            String axis = e.getKey();
            double[] freq = e.getValue()[0];
            double[] density = Np.div(e.getValue()[1], segments.get(axis));
            if ("PIEZO".equals(sensor) || Py.flag(enabled.get(axis), true)) fft.put(axis, new XY(Np.div(freq, 1000.0), density));
            Double level = rms(freq, density);
            if (level != null) axisRms.put(axis, level);
            details.add(axis + ": " + counts.get(axis) + "/" + chosen.size() + " 패킷, " + segments.get(axis) + " 구간");
        }
        Map<String, Object> summary = Opts.of(
            "srss", "XYZ 합성 SRSS: 계산 불가 (X/Y/Z 유효 PSD 필요)", "limit", "한계값: -",
            "judgement", "판정: 데이터 부족", "state", "none", "level", null, "limit_value", null);
        Map<String, Object> gn = Opts.of("ok", false, "f", List.of(), "y", List.of());
        boolean allAxes = sums.containsKey("X") && sums.containsKey("Y") && sums.containsKey("Z")
            && segments.get("X") > 0 && segments.get("Y") > 0 && segments.get("Z") > 0;
        if ("ADXL".equals(sensor) && allAxes) {
            double[] xf = sums.get("X")[0];
            if (xf.length > 1 && Np.arrayEqual(sums.get("Y")[0], xf) && Np.arrayEqual(sums.get("Z")[0], xf)) {
                double[] combined = new double[xf.length];
                for (String a : List.of("X", "Y", "Z")) {
                    double[] d = Np.div(sums.get(a)[1], segments.get(a));
                    for (int i = 0; i < combined.length; i++) combined[i] += d[i];
                }
                if (Py.flag(enabled.get("gN"), true)) {
                    gn = Opts.of("ok", true, "_f", Np.div(xf, 1000.0), "_y", combined, "text", "XYZ 합성 PSD");
                }
                Double level = rms(xf, combined);
                summary.put("level", level);
                summary.put("srss", "XYZ 합성 SRSS: " + Py.g(level, 6) + " " + unit + " RMS");
                if (unit.equals("mm/s")) {
                    double limitValue = limitFor.applyAsDouble(device);
                    boolean over = level > limitValue;
                    summary.put("limit", "속도 한계값: " + Py.g(limitValue, 6) + " mm/s RMS");
                    summary.put("judgement", over ? "판정: 초과" : "판정: 정상");
                    summary.put("state", over ? "over" : "ok");
                    summary.put("limit_value", limitValue);
                } else {
                    summary.put("limit", "속도 한계값: mm/s RMS 선택 시 비교");
                    summary.put("judgement", "판정: 단위 불일치로 비교 안 함");
                }
            } else {
                summary.put("judgement", "판정: PSD 주파수축 불일치");
            }
        } else if (!"ADXL".equals(sensor)) {
            summary.put("srss", "XYZ 합성 SRSS: MEMS X/Y/Z에만 적용");
            summary.put("judgement", "판정: MEMS 장치에서만 지원");
        }
        List<String> rmsParts = new ArrayList<>();
        for (Map.Entry<String, Object> e : axisRms.entrySet()) {
            rmsParts.add(e.getKey() + "=" + Py.g((Double) e.getValue(), 6) + " " + unit + " RMS");
        }
        String rmsText = rmsParts.isEmpty() ? "유효 데이터 없음" : String.join(", ", rmsParts);
        boolean shortOf = false;
        for (int s : segments.values()) if (s < target) shortOf = true;
        String status = (details.isEmpty() ? "유효 PSD 패킷 없음" : String.join(" | ", details))
            + " | 선택 " + chosen.size() + "/" + aw.amount() + " 패킷 | Overlap=" + Py.g(settings.overlap()) + "% | 목표="
            + settings.targetText() + "구간" + " | RMS: " + rmsText + (shortOf ? " | 목표 미달(구간 부족)" : "")
            + (aw.note().isEmpty() ? "" : " | " + aw.note());
        String formula;
        if (unit.equals("mm/s")) {
            formula = "PSD (속도): Pa[g²/Hz] → Pv[(mm/s)²/Hz] = Pa × (9806.65/(2πf))², f>0 → vRMS[mm/s] = √(Σ Pv×Δf)";
        } else if (unit.equals("g")) {
            formula = "PSD (가속도): Pa[g²/Hz] = Welch 구간 PSD 평균 → aRMS[g] = √(Σ Pa×Δf) | 속도 변환은 mm/s RMS 선택 시 적용";
        } else {
            formula = "PSD (" + unit + "): P[" + unit + "²/Hz] = Welch 구간 PSD 평균 → RMS[" + unit + "] = √(Σ P×Δf) | 속도 변환은 mm/s RMS 선택 시 적용";
        }
        String steps = psdSteps(sensor, options, settings, refs, segments, unit, rmsText, wb.name(), wb.beta());
        String title = "PSD | Window=" + wb.name() + " | 구간 N=" + settings.segmentText();
        if (!sums.isEmpty()) {
            double[] firstF = sums.values().iterator().next()[0];
            if (firstF.length > 1) title += " | Δf=" + Py.g(firstF[1] - firstF[0], 6) + " Hz";
        }
        Map<String, Object> psd = new LinkedHashMap<>(summary);
        psd.put("on", true);
        psd.put("axis_rms", axisRms);
        psd.put("unit", unit);
        psd.put("steps", steps);
        psd.put("title", title);
        psd.put("empty", fft.isEmpty());
        psd.put("segments", new LinkedHashMap<>(segments));
        psd.put("target", target);
        psd.put("warnings", psdWarnings(psd));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("_fft", fft);
        out.put("fft_label", "(" + unit + ")²/Hz");
        out.put("fft_x_label", "Frequency (kHz)");
        out.put("gn", gn);
        out.put("srss", Opts.of("ok", false, "f", List.of(), "y", List.of(), "text", title));
        out.put("srss_limit", Opts.of("ok", false, "f", List.of(), "y", List.of(), "value", summary.get("limit_value"), "text", "", "device", device));
        out.put("avg_status", status);
        out.put("psd_formula", formula);
        out.put("psd", psd);
        return out;
    }

    static String psdSteps(String sensor, Map<String, Object> options, PsdSettings settings, Map<String, double[]> refs,
                           Map<String, Integer> segments, String unit, String rmsText, String window, double beta) {
        if (refs.isEmpty()) return "PSD 계산 가능한 유효 패킷 없음";
        double[] ref0 = refs.values().iterator().next();
        double fs0 = ref0[0];
        int n0 = (int) ref0[1];
        int seg0 = settings.segment() == null ? n0 : settings.segment();
        double overlap = settings.overlap();
        int hop = Math.max(1, seg0 - (int) (seg0 * overlap / 100));
        int k0 = seg0 <= n0 ? (n0 - seg0 + 1 + hop - 1) / hop : 0;
        double[] win = SignalProc.fftWindow(seg0, window, beta);
        double gain = Np.dotSelf(win);
        Map<String, Object> block = Opts.block(options, "PIEZO".equals(sensor) ? "piezo" : "adxl");
        FilterSpec kw = filterKwargs(block.get("filters"), "FFT");
        String hpf = kw.hpf() ? "HPF=" + Py.g(kw.hpCutoff()) + "Hz/" + kw.hpOrder() + "차 Butterworth" : "HPF=OFF";
        String lpf;
        if (!kw.lpf()) lpf = "LPF=OFF";
        else if (kw.lpCutoff() == null) lpf = "LPF=Fs/2 상한(실제 필터 우회)";
        else lpf = "LPF=" + Py.g(kw.lpCutoff()) + "Hz/" + kw.lpOrder() + "차";
        String notch = kw.notch() ? "Notch=" + Py.g(kw.notchCenter()) + "Hz±" + Py.g(kw.notchWidth()) : "Notch=OFF";
        double df = fs0 / seg0;
        String step5;
        String step6;
        if (unit.equals("mm/s")) {
            step5 = "⑤ 속도 PSD: Pv(f) = Pa(f) × (9806.65/(2πf))²   [단위: (mm/s)²/Hz, f>0]";
            step6 = "⑥ 속도 RMS: vRMS = √(Σ Pv(f) × Δf), Δf=" + Py.g(df, 6) + "Hz → " + rmsText;
        } else if (unit.equals("g")) {
            step5 = "⑤ 가속도 PSD: Pa(f) = 평균된 PSD   [단위: g²/Hz] (속도 PSD 변환 미적용)";
            step6 = "⑥ 가속도 RMS: aRMS = √(Σ Pa(f) × Δf), Δf=" + Py.g(df, 6) + "Hz → " + rmsText;
        } else {
            step5 = "⑤ " + unit + " PSD: P(f) = 평균된 PSD   [단위: " + unit + "²/Hz] (속도 PSD 변환 미적용)";
            step6 = "⑥ " + unit + " RMS: RMS = √(Σ P(f) × Δf), Δf=" + Py.g(df, 6) + "Hz → " + rmsText;
        }
        List<String> segParts = new ArrayList<>();
        for (Map.Entry<String, Integer> e : segments.entrySet()) segParts.add(e.getKey() + "=" + e.getValue() + "구간");
        return String.join("\n", List.of(
            "① 원본: Fs=" + Py.g(fs0) + "Hz, N=" + n0 + ", T=N/Fs=" + Py.g(n0 / fs0, 6) + "s, 원본 Δf=" + Py.g(fs0 / n0, 6) + "Hz",
            "② 전처리: " + hpf + ", " + lpf + ", " + notch + ", Window=" + window + ", Σw²=" + Py.g(gain, 6),
            "③ Welch: 구간 N=" + seg0 + ", Δf=Fs/N=" + Py.g(df, 6) + "Hz, Overlap=" + Py.g(overlap) + "%, 이동=" + hop + "샘플, 패킷당 최대 " + k0 + "구간",
            "④ 평균: Pavg(f)=Σ PSD_i(f)/M, 목표 M=" + settings.targetText() + ", 실제 " + (segParts.isEmpty() ? "0구간" : String.join(", ", segParts)),
            step5,
            step6));
    }

    @SuppressWarnings("unchecked")
    static List<String> psdWarnings(Map<String, Object> psd) {
        List<String> lines = new ArrayList<>();
        if (!"mm/s".equals(psd.get("unit"))) {
            lines.add("⚠ 단위 불일치: 사용자 한계값은 mm/s RMS 기준입니다. 현재 표시 단위와 비교할 수 없어 정상/초과 판정을 하지 않습니다.");
        }
        int target = psd.get("target") == null ? 0 : ((Number) psd.get("target")).intValue();
        Map<String, Integer> segments = (Map<String, Integer>) psd.getOrDefault("segments", Map.of());
        if (segments.isEmpty()) {
            lines.add("PSD 평균 상태: 아직 계산 가능한 패킷이 없습니다.");
        } else {
            List<String> keys = new ArrayList<>(segments.keySet());
            java.util.Collections.sort(keys);
            List<String> shortList = new ArrayList<>();
            List<String> all = new ArrayList<>();
            for (String a : keys) {
                int k = segments.get(a);
                if (k < target) shortList.add(a + " " + k + "/" + target + "구간 (부족 " + (target - k) + ")");
                all.add(a + " " + k + "/" + target + "구간");
            }
            if (!shortList.isEmpty()) {
                lines.add("⚠ PSD 평균 목표 미달: " + String.join(", ", shortList)
                    + " · 확보된 구간만 평균했습니다. 'FFT 평균'을 켜고 개수를 늘리면 여러 패킷을 누적합니다.");
            } else {
                lines.add("✓ PSD 평균 목표 충족: " + String.join(", ", all));
            }
        }
        if ("mm/s".equals(psd.get("unit"))) {
            lines.add("ℹ PSD 그래프 Y축은 (mm/s)²/Hz이므로 SRSS·한계값 수평선은 표시하지 않습니다. RMS 판정은 PSD 결과 칸에서 확인합니다.");
        }
        return lines;
    }

    // ---------------------------------------------------------------- 진입점: 곡선
    static Map<String, Object> packTrace(Map<String, Object> item) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : item.entrySet()) {
            if (!e.getKey().startsWith("_")) out.put(e.getKey(), e.getValue());
        }
        if (item.containsKey("_f")) {
            ViewPack.Pair p = ViewPack.packPair((double[]) item.get("_f"), (double[]) item.get("_y"));
            out.put("f", p.x());
            out.put("y", p.y());
        }
        return out;
    }

    /** 패킷 목록에서 index 패킷의 RAW/FFT(또는 PSD)·SRSS·gN·한계선·계산식·회전 후보. */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> curves(String sensor, List<Packet> packets, int index, Map<String, Object> options,
                                             String device, ToDoubleFunction<String> limitFor) {
        ToDoubleFunction<String> look = limitFor != null ? limitFor : d -> Limits.ZONE_LIMIT_DEFAULT;
        if (packets == null || packets.isEmpty()) throw new DspError("계산할 진동 패킷이 없습니다.");
        index = Math.max(0, Math.min(packets.size() - 1, index));
        Packet packet = packets.get(index);
        boolean psdMode = Py.flag((Py.truthy(options.get("psd")) ? Opts.map(options.get("psd")) : Opts.map(null)).get("on"));
        Averaged averaged = psdMode ? Averaged.EMPTY : average(sensor, packets, index, options);
        Map<String, Object> out = "PIEZO".equals(sensor)
            ? piezoCurves(packet, averaged, options)
            : adxlCurves(packet, averaged, options, packets, index, device, look);
        out.put("avg_status", averaged.status());
        if (!averaged.formula().isEmpty()) out.put("formula", out.get("formula") + "\n" + averaged.formula());
        if (!averaged.chip().isEmpty()) out.put("info", Py.strOrEmpty(out.get("info")) + " | " + averaged.chip());
        if (psdMode) {
            try {
                Map<String, Object> psd = packetPsd(sensor, packets, index, options, device, look);
                for (String k : List.of("_fft", "fft_label", "fft_x_label", "gn", "srss", "srss_limit", "avg_status", "psd")) {
                    out.put(k, psd.get(k));
                }
                List<String> kept = new ArrayList<>();
                for (String p : Py.strOrEmpty(out.get("info")).split(" \\| ", -1)) {
                    if (!p.isEmpty() && !p.contains(" Hz / ") && !p.startsWith("peak ")) kept.add(p);
                }
                Map<String, Object> psdInfo = (Map<String, Object>) psd.get("psd");
                for (Map.Entry<String, Object> e : ((Map<String, Object>) psdInfo.get("axis_rms")).entrySet()) {
                    kept.add(e.getKey() + " PSD RMS=" + Py.g((Double) e.getValue(), 6) + " " + psdInfo.get("unit"));
                }
                out.put("info", String.join(" | ", kept));
                List<String> fl = new ArrayList<>();
                for (Object s : new Object[] {out.get("formula"), psd.get("psd_formula")}) {
                    if (Py.truthy(s)) fl.add((String) s);
                }
                out.put("formula", String.join("\n", fl));
            } catch (DspError | ArithmeticException ex) {
                String msg = ex.getMessage();
                out.put("_fft", new LinkedHashMap<String, XY>());
                out.put("gn", Opts.of("ok", false, "f", List.of(), "y", List.of()));
                out.put("srss", Opts.of("ok", false, "f", List.of(), "y", List.of(), "text", "PSD 오류: " + msg));
                out.put("srss_limit", Opts.of("ok", false, "f", List.of(), "y", List.of(), "value", null));
                out.put("avg_status", "PSD 오류: " + msg);
                out.put("psd", Opts.of("on", true, "error", msg, "srss", "XYZ 합성 SRSS: 계산 오류", "limit", "한계값: -",
                    "judgement", "판정: PSD 오류", "state", "none", "steps", "", "warnings", List.of("PSD 계산 오류: " + msg)));
            }
        }
        Map<String, Object> series = new LinkedHashMap<>();
        for (Map.Entry<String, XY> e : ((Map<String, XY>) out.remove("_series")).entrySet()) {
            ViewPack.Pair p = ViewPack.packPair(e.getValue().x(), e.getValue().y());
            series.put(e.getKey(), Opts.of("t", p.x(), "y", p.y()));
        }
        Map<String, Object> fft = new LinkedHashMap<>();
        for (Map.Entry<String, XY> e : ((Map<String, XY>) out.remove("_fft")).entrySet()) {
            ViewPack.Pair p = ViewPack.packPair(e.getValue().x(), e.getValue().y());
            fft.put(e.getKey(), Opts.of("f", p.x(), "y", p.y()));
        }
        out.remove("_spectra");
        out.put("series", series);
        out.put("fft", fft);
        for (String key : List.of("gn", "srss", "srss_limit")) {
            if (out.get(key) instanceof Map<?, ?> m) out.put(key, packTrace((Map<String, Object>) m));
        }
        out.put("fft_log_x", Py.flag(options.get("fft_log_x")));
        out.put("fft_log_y", Py.flag(options.get("fft_log_y")));
        Object ac = options.get("fft_avg_count");
        out.put("fft_avg", Opts.of("on", Py.flag(options.get("fft_avg")) && !psdMode, "count", Py.truthy(ac) ? Py.str(ac) : "16"));
        return out;
    }

    // ---------------------------------------------------------------- 속도 RMS 시간 이력
    /** 세트(MEMS) 또는 패킷(PIEZO)마다 독립 Welch PSD 속도 RMS(mm/s) 시간 이력. */
    public static Map<String, Object> velocityHistory(String sensor, List<Packet> packets, Map<String, Object> options, String device,
                                                      ToDoubleFunction<String> limitFor) {
        ToDoubleFunction<String> look = limitFor != null ? limitFor : d -> Limits.ZONE_LIMIT_DEFAULT;
        PsdSettings settings = psdSettings(options);
        if (packets == null || packets.isEmpty()) throw new DspError("시간 이력을 계산할 데이터가 없습니다.");
        Double limitValue = "ADXL".equals(sensor) ? look.applyAsDouble(device) : null;
        List<Map<String, Object>> rows = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        int number = 0;
        for (Packet packet : packets) {
            number++;
            String stamp = packet.time();
            String label = "ADXL".equals(sensor) ? "세트" : "패킷";
            if (stamp.isEmpty()) {
                skipped.add(number + "번째 " + label + ": 수신 시각 없음");
                continue;
            }
            try {
                double t = PyTime.epochMs(stamp);
                List<Long> ids = packet.ids == null ? List.of() : packet.ids;
                if ("ADXL".equals(sensor)) {
                    if (!packet.hasXyz()) throw new DspError("X/Y/Z 불완전");
                    Map<String, Double> values = new LinkedHashMap<>();
                    Map<String, Object> used = new LinkedHashMap<>();
                    for (String axis : List.of("X", "Y", "Z")) {
                        AxisPsd ap = axisPsd("ADXL", packet.wave(axis), options, settings, "mm/s", settings.target());
                        Double level = rms(ap.freq(), ap.density());
                        if (ap.used() < 1 || level == null) throw new DspError("PSD 구간 부족");
                        values.put(axis, level);
                        used.put(axis, ap.used());
                    }
                    double x = values.get("X");
                    double y = values.get("Y");
                    double z = values.get("Z");
                    double srss = Math.sqrt(x * x + y * y + z * z);
                    double lim = limitValue == null || limitValue == 0.0 ? Double.POSITIVE_INFINITY : limitValue;
                    rows.add(Opts.of("set", number, "packet_no", packet.no(number), "received_at", stamp, "t", t,
                        "x", x, "y", y, "z", z, "srss", srss, "over", srss > lim, "segments", used, "packetIds", ids));
                } else {
                    Wave w = packet.wave("PIEZO");
                    if (w == null) throw new DspError("PIEZO 없음");
                    AxisPsd ap = axisPsd("PIEZO", w, options, settings, "mm/s", settings.target());
                    Double level = rms(ap.freq(), ap.density());
                    if (ap.used() < 1 || level == null) throw new DspError("PSD 구간 부족");
                    rows.add(Opts.of("set", number, "packet_no", packet.no(number), "received_at", stamp, "t", t,
                        "vrms", level, "over", false, "segments", Opts.of("PIEZO", ap.used()), "packetIds", ids));
                }
            } catch (DspError | ArithmeticException ex) {
                skipped.add(number + "번째 " + label + ": " + ex.getMessage());
            }
        }
        rows.sort((a, b) -> Double.compare((Double) a.get("t"), (Double) b.get("t")));
        if (rows.isEmpty()) {
            throw new DspError("유효한 RMS를 계산하지 못했습니다. " + String.join(" / ", skipped.subList(0, Math.min(3, skipped.size()))));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("sensor", sensor);
        out.put("rows", rows);
        out.put("skipped", skipped);
        out.put("limit", limitValue);
        out.put("device", device);
        out.put("count", packets.size());
        out.put("settings", Opts.of("segment", settings.segmentText(), "overlap", settings.overlap(), "target", settings.target()));
        return out;
    }
}
