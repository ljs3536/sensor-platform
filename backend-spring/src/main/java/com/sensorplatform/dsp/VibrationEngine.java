package com.sensorplatform.dsp;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * 진동·초음파 분석 계산 진입점 (compute {@code app/vibration_service.py} 이식).
 * <p>
 * DB 조회는 호출자(Spring 서비스)가 하고, 여기에는 이미 읽은 packet 행(맵)과 설정 출처만 넘긴다.
 * 행 맵 키는 DB 컬럼명 그대로(id, mac, received_at, sensor_type, axis, seq, sample_rate, sample_count,
 * sensor_data_hex, source, acq_status).
 */
public final class VibrationEngine {

    private VibrationEngine() {}

    public static final String FFT_CHECK_NOTE =
        "① 입력 -> ② 양측 FFT -> ③ 단측 FFT | ② 복소수 FFT -> ④ IFFT 복원 · 평균 제거/SRSS/물리단위 보정은 검증 제외";

    /** 통계 기본 필터. */
    public static Map<String, Object> defaultStatFilters() {
        return Opts.of(
            "hpf", Opts.of("on", true, "hz", 10.0, "order", 4),
            "lpf", Opts.of("on", true, "hz", 1000.0, "order", 4),
            "notch", Opts.of("on", false, "hz", 975.0, "width", 20.0));
    }

    public static Map<String, Object> defaultStatPsd() {
        return Opts.of("segment", "전체", "overlap", 50.0, "target", 30);
    }

    public static Map<String, Object> defaultStatPiezo() {
        return Opts.of("vmax", 3.89, "amax", 4096.0, "sensitivity", 100.0);
    }

    private static Map<String, Object> filterBlock(double hpfHz, double lpfHz) {
        return Opts.of(
            "HPF", Opts.of("raw", false, "fft", false, "freq", hpfHz, "extra", 4),
            "LPF", Opts.of("raw", false, "fft", false, "freq", lpfHz, "extra", 4, "auto", true),
            "Notch", Opts.of("raw", false, "fft", false, "freq", 975.0, "extra", 20.0));
    }

    /** 분석 화면 기본 옵션 (현재 저장된 MEMS 보정·g/LSB 반영). */
    public static Map<String, Object> defaultAnalysisOptions(DspSettings s) {
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("fft_log_x", false);
        o.put("fft_log_y", false);
        o.put("fft_avg", false);
        o.put("fft_avg_count", "16");
        o.put("psd", Opts.of("on", false, "segment", "전체", "overlap", 50.0, "target", 30));
        o.put("piezo", Opts.of(
            "raw_unit", AnalysisCurves.PIEZO_RAW_UNITS.get(0),
            "fft_unit", AnalysisCurves.PIEZO_FFT_UNITS.get(0),
            "vmax", 3.89, "amax", 4096.0, "sensitivity", 100.0,
            "window", "Blackman",
            "window_correction", SignalProc.DEFAULT_WINDOW_CORRECTION,
            "window_n", "전체",
            "filters", filterBlock(10.0, 3000.0)));
        o.put("adxl", Opts.of(
            "axes", Opts.of("X", true, "Y", true, "Z", true, "gN", true, "SRSS", true),
            "raw_unit", AnalysisCurves.ADXL_RAW_UNITS.get(0),
            "fft_unit", AnalysisCurves.ADXL_FFT_UNITS.get(0),
            "g_per_lsb", s.gPerLsb(),
            "window", "Blackman",
            "window_correction", SignalProc.DEFAULT_WINDOW_CORRECTION,
            "window_n", "전체",
            "beta", 8.6,
            "filters", filterBlock(10.0, 1000.0),
            "correction", s.memsCorrection(),
            "rpm", 1800.0,
            "rot_axis", "X",
            "rot_type", "미지정"));
        return o;
    }

    /** 요청 옵션을 기본 옵션 위에 병합. */
    public static Map<String, Object> resolveOptions(Object raw, DspSettings s) {
        return Opts.merge(defaultAnalysisOptions(s), raw);
    }

    // ---------------------------------------------------------------- IFFT 왕복 검증
    /** fft-check 미리보기용 균일 솎아내기 (최대 160점). */
    static List<List<Double>> decimate(double[] x, double[] y) {
        int limit = 160;
        int count = Math.min(x.length, y.length);
        List<Double> xs = new ArrayList<>();
        List<Double> ys = new ArrayList<>();
        if (count == 0) return List.of(xs, ys);
        int step = Math.max(1, (int) Math.ceil(count / (double) limit));
        int last = -1;
        for (int i = 0; i < count; i += step) {
            xs.add(x[i]);
            ys.add(y[i]);
            last = i;
        }
        if (last != count - 1) {
            xs.add(x[count - 1]);
            ys.add(y[count - 1]);
        }
        return List.of(xs, ys);
    }

    /** 축별 (라벨, 원시 파형, Fs). */
    public record RawRecord(String label, double[] samples, double fs) {}

    /** 각 축 FFT → IFFT 왕복 검증 결과. */
    public static Map<String, Object> fftCheckFrames(List<RawRecord> records, String title) {
        List<Map<String, Object>> axes = new ArrayList<>();
        for (RawRecord r : records) {
            Map<String, Object> d = SignalProc.fftRoundtripDiagnostic(r.samples(), r.fs());
            List<List<Double>> two = decimate((double[]) d.get("f"), (double[]) d.get("magnitude"));
            List<List<Double>> one = decimate((double[]) d.get("single_f"), (double[]) d.get("single_magnitude"));
            Map<String, Object> a = new LinkedHashMap<>();
            a.put("label", r.label());
            a.put("passed", d.get("passed"));
            a.put("max_error", d.get("max_error"));
            a.put("rms_error", d.get("rms_error"));
            a.put("imag_error", d.get("imag_error"));
            a.put("n", d.get("n"));
            a.put("fs", d.get("fs"));
            a.put("text", SignalProc.fftDiagnosticText(d, r.label()));
            a.put("two_sided", Opts.of("f", two.get(0), "y", two.get(1)));
            a.put("single_sided", Opts.of("f", one.get(0), "y", one.get(1)));
            axes.add(a);
        }
        if (axes.isEmpty()) {
            return Opts.of("ok", false, "passed", null, "title", title, "note", FFT_CHECK_NOTE,
                "message", "선택된 RAW 데이터가 없습니다.", "axes", List.of());
        }
        boolean passed = true;
        for (Map<String, Object> a : axes) passed &= Boolean.TRUE.equals(a.get("passed"));
        return Opts.of("ok", true, "passed", passed, "title", title, "note", FFT_CHECK_NOTE,
            "message", passed ? "IFFT PASS" : "IFFT FAIL", "axes", axes);
    }

    private static List<RawRecord> rawRecords(Packet p) {
        List<RawRecord> recs = new ArrayList<>();
        for (Map.Entry<String, Packet.Wave> e : p.waves.entrySet()) {
            recs.add(new RawRecord(e.getKey(), e.getValue().raw(), e.getValue().fs()));
        }
        return recs;
    }

    // ---------------------------------------------------------------- 수신 프레임
    /** 수신 모니터·fft-check 프레임(HEX) 계산. */
    public static Map<String, Object> computeFromFrames(String sensorType, List<Map<String, Object>> frames, Object optionsRaw,
                                                        String mode, String device, DspSettings s) {
        String sensor = "PIEZO".equalsIgnoreCase(Py.strOrEmpty(sensorType)) ? "PIEZO" : "ADXL";
        Map<String, Object> options = resolveOptions(optionsRaw, s);
        Packet packet = AnalysisCurves.packetFromFrames(sensor, frames, "");
        if (packet.waves.isEmpty()) throw new DspError("계산할 진동 프레임이 없습니다.");
        if ("fft_check".equals(mode) || "ifft".equals(mode)) {
            return fftCheckFrames(rawRecords(packet), device == null || device.isEmpty() ? sensor : device);
        }
        return AnalysisCurves.curves(sensor, List.of(packet), 0, options, device, s.limitLookup());
    }

    // ---------------------------------------------------------------- DB 패킷 묶음
    /** 요청 묶음(세트/패킷)의 센서·MAC·패킷 목록. */
    public record Loaded(String sensorType, String device, List<Packet> packets) {}

    /** {@code _groups_of}. */
    public static List<List<Long>> groupsOf(List<Long> packetIds, List<List<Long>> groups) {
        List<List<Long>> clean = new ArrayList<>();
        if (groups != null) {
            for (List<Long> g : groups) if (g != null && !g.isEmpty()) clean.add(new ArrayList<>(g));
        }
        if (!clean.isEmpty()) return clean;
        if (packetIds == null || packetIds.isEmpty()) throw new DspError("packetIds 또는 groups가 필요합니다.");
        return List.of(new ArrayList<>(packetIds));
    }

    /** 요청한 packet id 전체(중복 제거·오름차순). */
    public static List<Long> flatIds(List<List<Long>> groups) {
        return new ArrayList<>(new TreeSet<>(groups.stream().flatMap(List::stream).toList()));
    }

    /** {@code _load_packets}: rows는 received_at, id 오름차순으로 읽은 행. */
    public static Loaded loadPackets(List<List<Long>> groups, List<Map<String, Object>> rows) {
        if (rows == null || rows.isEmpty()) throw new DspError("요청한 packetIds에 해당하는 패킷이 없습니다.");
        Map<Long, Map<String, Object>> byId = new LinkedHashMap<>();
        for (Map<String, Object> r : rows) byId.put(((Number) r.get("id")).longValue(), r);
        Map<String, Object> head = byId.getOrDefault(groups.get(0).get(0), rows.get(0));
        String sensorType = Py.str(head.get("sensor_type")).toUpperCase();
        if (!sensorType.equals("PIEZO") && !sensorType.equals("ADXL")) throw new DspError("진동 패킷이 아닙니다: " + sensorType);
        String device = Py.str(head.get("mac"));
        List<Packet> packets = new ArrayList<>();
        int number = 0;
        for (List<Long> group : groups) {
            number++;
            List<Map<String, Object>> grp = new ArrayList<>();
            for (Long id : group) {
                Map<String, Object> r = byId.get(id);
                if (r == null) continue;
                if (Py.str(r.get("sensor_type")).toUpperCase().equals(sensorType) && Py.str(r.get("mac")).equals(device)) grp.add(r);
            }
            if (grp.isEmpty()) {
                Packet p = new Packet();
                p.no = number;
                p.ids = new ArrayList<>(group);
                packets.add(p);
                continue;
            }
            packets.add(AnalysisCurves.packetFromRows(sensorType, grp, number));
        }
        return new Loaded(sensorType, device, packets);
    }

    /** 분석 화면 계산 (groups = 화면 목록 순서 묶음, index = 지금 묶음). */
    public static Map<String, Object> computeVibrationPackets(List<List<Long>> groups, int index, List<Map<String, Object>> rows,
                                                              Object optionsRaw, String mode, DspSettings s) {
        List<List<Long>> grp = groups;
        index = Math.max(0, Math.min(grp.size() - 1, index));
        boolean check = "fft_check".equals(mode) || "ifft".equals(mode);
        if (check) {
            grp = List.of(grp.get(index));
            index = 0;
        }
        Loaded l = loadPackets(grp, rows);
        Map<String, Object> options = resolveOptions(optionsRaw, s);
        Map<String, Object> result = check
            ? fftCheckFrames(rawRecords(l.packets().get(0)), l.device())
            : AnalysisCurves.curves(l.sensorType(), l.packets(), index, options, l.device(), s.limitLookup());
        List<Long> ids = new ArrayList<>();
        List<Long> metaIds = l.packets().get(index).ids;
        if (metaIds != null) for (Long id : metaIds) if (id != null) ids.add(id);
        result.put("packetIds", ids);
        result.put("mac", l.device());
        return result;
    }

    /** 속도 RMS 시간 이력. */
    public static Map<String, Object> computeVelocityHistory(List<List<Long>> groups, List<Map<String, Object>> rows,
                                                             Object optionsRaw, DspSettings s) {
        Loaded l = loadPackets(groups, rows);
        Map<String, Object> options = resolveOptions(optionsRaw, s);
        Map<String, Object> out = AnalysisCurves.velocityHistory(l.sensorType(), l.packets(), options, l.device(), s.limitLookup());
        out.put("mac", l.device());
        return out;
    }

    // ---------------------------------------------------------------- 초음파
    /** 초음파 패킷 → 크기(M)·추정 dB SPL·피크 정보 (rows는 received_at, id 순). */
    public static Map<String, Object> computeUltrasonicPackets(List<Map<String, Object>> rows, UltrasonicDb.Config cfg) {
        if (rows == null || rows.isEmpty()) throw new DspError("요청한 packetIds에 해당하는 패킷이 없습니다.");
        String formula = UltrasonicDb.describe(cfg);
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            Decode.Ultra u = Decode.decodeUltrasonicHex(row.get("sensor_data_hex"));
            double[] level = UltrasonicDb.toDbSpl(u.freqKhz(), u.amp(), cfg);
            int[] idx = ViewPack.envelopeIndex(u.amp());
            List<Double> dbSpl = new ArrayList<>(idx.length);
            for (int i : idx) dbSpl.add(Double.isFinite(level[i]) ? Py.round(level[i], 6) : null);
            int peak = u.amp().length > 0 ? Np.argmax(u.amp(), 0) : 0;
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("packetId", ((Number) row.get("id")).longValue());
            item.put("mac", Py.str(row.get("mac")));
            item.put("receivedAt", PyTime.iso(row.get("received_at")));
            item.put("freqKhz", ViewPack.take(u.freqKhz(), idx, true));
            item.put("magnitude", ViewPack.take(u.amp(), idx, false));
            item.put("dbSpl", dbSpl);
            item.put("dbLabel", UltrasonicDb.UNIT_LABEL);
            item.put("dbFormula", formula);
            item.put("info", "시작 " + u.minKhz() + " kHz / 간격 " + u.intervalHz() + " Hz / 320 bins"
                + " | peak " + Py.f(u.freqKhz()[peak], 3) + " kHz : " + Py.g(u.amp()[peak], 6));
            items.add(item);
        }
        return Opts.of("items", items, "dbFormula", formula);
    }

    // ---------------------------------------------------------------- 매시간 진동 통계 (stat_profile)
    /** 새 통계 기준 기본값. */
    public static Map<String, Object> defaultStatProfileSettings(DspSettings s) {
        return Opts.of(
            "g_per_lsb", s.gPerLsb(),
            "correction", s.memsCorrection(),
            "filters", defaultStatFilters(),
            "window", Opts.of("name", "Blackman", "beta", 8.6),
            "psd", defaultStatPsd(),
            "piezo", defaultStatPiezo());
    }

    private static double floatOr(Map<String, Object> m, String key, double def) {
        return m.containsKey(key) ? Py.toFloat(m.get(key)) : def;
    }

    /** stat_profile 설정 → 패킷 Fs에 맞춘 분석 옵션 (Nyquist 이상 필터는 자동 끔). */
    @SuppressWarnings("unchecked")
    static Map<String, Object> statOptionsForFs(Map<String, Object> settings, double fs) {
        Map<String, Object> options = defaultAnalysisOptions(DspSettings.factory());
        Map<String, Object> f = Py.truthy(settings.get("filters")) ? Opts.map(settings.get("filters")) : defaultStatFilters();
        double nyquist = fs / 2.0;
        Map<String, Object> hpf = Py.truthy(f.get("hpf")) ? Opts.map(f.get("hpf")) : Opts.map(null);
        Map<String, Object> lpf = Py.truthy(f.get("lpf")) ? Opts.map(f.get("lpf")) : Opts.map(null);
        Map<String, Object> notch = Py.truthy(f.get("notch")) ? Opts.map(f.get("notch")) : Opts.map(null);
        double hpfHz = floatOr(hpf, "hz", 10.0);
        double lpfHz = floatOr(lpf, "hz", 1000.0);
        double notchHz = floatOr(notch, "hz", 975.0);
        double notchW = floatOr(notch, "width", 20.0);
        boolean hpfOn = Py.truthy(hpf.get("on")) && 0.0 < hpfHz && hpfHz < nyquist;
        boolean lpfOn = Py.truthy(lpf.get("on")) && 0.0 < lpfHz && lpfHz < nyquist;
        boolean notchOn = Py.truthy(notch.get("on")) && 0.0 < notchHz - notchW / 2.0 && notchHz + notchW / 2.0 < nyquist;
        Map<String, Object> flt = Opts.of(
            "HPF", Opts.of("raw", false, "fft", hpfOn, "freq", hpfHz, "extra", (int) Py.toInt(hpf.containsKey("order") ? hpf.get("order") : 4)),
            "LPF", Opts.of("raw", false, "fft", lpfOn, "freq", lpfHz, "extra", (int) Py.toInt(lpf.containsKey("order") ? lpf.get("order") : 4),
                "auto", !lpfOn),
            "Notch", Opts.of("raw", false, "fft", notchOn, "freq", notchHz, "extra", notchW));
        Map<String, Object> win = Py.truthy(settings.get("window")) ? Opts.map(settings.get("window")) : Opts.of("name", "Blackman", "beta", 8.6);
        Map<String, Object> adxl = (Map<String, Object>) options.get("adxl");
        adxl.put("filters", flt);
        adxl.put("g_per_lsb", floatOr(settings, "g_per_lsb", Mems.DEFAULT_G_PER_LSB));
        adxl.put("correction", Mems.validate(settings.get("correction")));
        adxl.put("window", Py.truthy(win.get("name")) ? Py.str(win.get("name")) : "Blackman");
        adxl.put("beta", floatOr(win, "beta", 8.6));
        Map<String, Object> piezo = (Map<String, Object>) options.get("piezo");
        piezo.put("filters", Opts.deepCopy(flt));
        piezo.put("window", Py.truthy(win.get("name")) ? Py.str(win.get("name")) : "Blackman");
        piezo.putAll(Py.truthy(settings.get("piezo")) ? Opts.map(settings.get("piezo")) : defaultStatPiezo());
        Map<String, Object> psd = new LinkedHashMap<>(Py.truthy(settings.get("psd")) ? Opts.map(settings.get("psd")) : defaultStatPsd());
        psd.put("on", true);
        options.put("psd", psd);
        return options;
    }

    /** 통계용 단일 축 Welch PSD ({@code vibration_service._compute_psd_axis}). */
    static AnalysisCurves.AxisPsd statPsdAxis(String sensor, double[] samples, double fs, Map<String, Object> options, String unit,
                                             Integer maxSegments) {
        Map<String, Object> psdOpt = Py.truthy(options.get("psd")) ? Opts.map(options.get("psd")) : Opts.map(null);
        Object st = psdOpt.get("segment");
        String segText = (Py.truthy(st) ? Py.str(st) : "전체").strip();
        if (!SignalProc.PSD_SEGMENTS.contains(segText)) throw new DspError("PSD 구간 N 오류: " + segText);
        Integer segment = segText.equals("전체") ? null : Integer.valueOf(segText);
        double overlap = Py.num(psdOpt.get("overlap"), 50.0);
        Map<String, Object> block = Opts.block(options, "PIEZO".equals(sensor) ? "piezo" : "adxl");
        Object wn = block.get("window");
        String window = (Py.truthy(wn) ? Py.str(wn) : "Blackman").strip();
        if (!SignalProc.FFT_WINDOWS.contains(window)) window = "Blackman";
        double beta = "ADXL".equals(sensor) ? Py.num(block.get("beta"), 8.6) : 8.6;
        double[] src = SignalProc.spectralFilter(Np.minus(samples, Np.mean(samples)), fs,
            AnalysisCurves.filterKwargs(block.get("filters"), "FFT"));
        SignalProc.Psd psd = SignalProc.welchPacketPsd(src, fs, window, segment, overlap, beta, maxSegments);
        double[] freq = psd.freq();
        double[] power = psd.power();
        if ("PIEZO".equals(sensor)) {
            if (!unit.equals("Count")) {
                double scale = 1000.0 * Py.num(block.get("vmax"), 3.89) / Py.num(block.get("amax"), 4096.0);
                if (!unit.equals("mV")) scale /= Py.num(block.get("sensitivity"), 100.0);
                power = Np.times(power, scale * scale);
            }
        } else {
            if (!unit.equals("Count")) {
                double scale = Py.num(block.get("g_per_lsb"), Mems.DEFAULT_G_PER_LSB);
                power = Np.times(power, scale * scale);
            }
            Mems.Correction corr = Mems.Correction.of(Mems.validate(block.get("correction")));
            SignalProc.Spectrum c = Mems.correctedFft(freq, Np.sqrt(power), corr, !unit.equals("Count"));
            freq = c.freq();
            power = Np.square(c.amp());
            if (corr.frequencyEnabled()) power = Np.times(power, corr.frequencyDivisor());
        }
        if (unit.equals("mm/s")) power = velocityPsd(freq, power);
        return new AnalysisCurves.AxisPsd(freq, power, psd.used(), fs, samples.length);
    }

    /** Pv(f) = Pa(f) × (G0/(2πf))², f&gt;0. */
    static double[] velocityPsd(double[] freq, double[] acc) {
        double[] vel = new double[acc.length];
        for (int i = 0; i < acc.length; i++) {
            if (freq[i] > 0) {
                double k = SignalProc.G0 / (2.0 * Math.PI * freq[i]);
                vel[i] = acc[i] * (k * k);
            }
        }
        return vel;
    }

    private static int statTarget(Map<String, Object> settings) {
        Map<String, Object> psd = Py.truthy(settings.get("psd")) ? Opts.map(settings.get("psd")) : defaultStatPsd();
        return (int) Py.toInt(psd.containsKey("target") ? psd.get("target") : 30);
    }

    /** X/Y/Z 1세트 통계 (가속도 g, 3축 합성 SRSS 속도 mm/s). axisRows: X/Y/Z → packet 행. */
    public static Map<String, Object> computeAdxlSetStats(Map<String, Map<String, Object>> axisRows, Map<String, Object> settings) {
        List<Long> rates = new ArrayList<>();
        List<Integer> counts = new ArrayList<>();
        double[] aTime = new double[3];
        double[] aPsd = new double[3];
        double[] vRms = new double[3];
        double peak = 0.0;
        double gPerLsb = floatOr(settings, "g_per_lsb", Mems.DEFAULT_G_PER_LSB);
        int target = statTarget(settings);
        int i = 0;
        for (String axis : List.of("X", "Y", "Z")) {
            Map<String, Object> row = axisRows.get(axis);
            Decode.Vib v = Decode.decodeVibrationHex("ADXL", row.get("sensor_data_hex"), row.get("sample_rate"), row.get("sample_count"), true);
            double[] raw = v.samples();
            double fs = v.fs();
            if (raw.length < 2 || !Double.isFinite(fs) || fs <= 0) throw new DspError(axis + ": 샘플/Fs 오류");
            Map<String, Object> opts = statOptionsForFs(settings, fs);
            rates.add(Py.roundInt(fs));
            counts.add(raw.length);
            double[] filtered = SignalProc.spectralFilter(Np.minus(raw, Np.mean(raw)), fs,
                AnalysisCurves.filterKwargs(Opts.block(opts, "adxl").get("filters"), "FFT"));
            double[] grams = Np.times(filtered, gPerLsb);
            aTime[i] = Math.sqrt(Np.mean(Np.square(grams)));
            peak = Math.max(peak, Np.maxAbs(grams));
            AnalysisCurves.AxisPsd ap = statPsdAxis("ADXL", raw, fs, opts, "g", target);
            if (ap.used() < 1 || ap.freq().length < 2) throw new DspError(axis + ": PSD 구간 부족");
            double df = ap.freq()[1] - ap.freq()[0];
            double[] vel = velocityPsd(ap.freq(), ap.density());
            aPsd[i] = Math.sqrt(Math.max(0.0, Np.sum(ap.density()) * df));
            vRms[i] = Math.sqrt(Math.max(0.0, Np.sum(vel) * df));
            i++;
        }
        if (new LinkedHashSet<>(rates).size() != 1 || new LinkedHashSet<>(counts).size() != 1) {
            throw new DspError("X/Y/Z 샘플 수 또는 Fs 불일치");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("sample_rate", rates.get(0));
        out.put("sample_count", counts.get(0));
        out.put("g_per_lsb", gPerLsb);
        out.put("rms", Math.sqrt(sumSq(aTime)));
        out.put("peak", peak);
        out.put("srss", Math.sqrt(sumSq(aPsd)));
        out.put("srss_mms", Math.sqrt(sumSq(vRms)));
        out.put("x_mms", vRms[0]);
        out.put("y_mms", vRms[1]);
        out.put("z_mms", vRms[2]);
        return out;
    }

    private static double sumSq(double[] v) {
        double s = 0;
        for (double x : v) s += x * x;
        return s;
    }

    /** PIEZO 패킷 1건 통계. */
    public static Map<String, Object> computePiezoPacketStats(Map<String, Object> row, Map<String, Object> settings) {
        Decode.Vib v = Decode.decodeVibrationHex("PIEZO", row.get("sensor_data_hex"), row.get("sample_rate"), row.get("sample_count"),
            Py.truthy(row.get("acq_status")));
        double[] raw = v.samples();
        double fs = v.fs();
        if (raw.length < 2 || !Double.isFinite(fs) || fs <= 0) throw new DspError("PIEZO: 샘플/Fs 오류");
        Map<String, Object> opts = statOptionsForFs(settings, fs);
        Map<String, Object> p = Py.truthy(settings.get("piezo")) ? Opts.map(settings.get("piezo")) : defaultStatPiezo();
        double scale = 1000.0 * Py.toFloat(p.get("vmax")) / Py.toFloat(p.get("amax")) / Py.toFloat(p.get("sensitivity"));
        double[] filtered = SignalProc.spectralFilter(Np.minus(raw, Np.mean(raw)), fs,
            AnalysisCurves.filterKwargs(Opts.block(opts, "piezo").get("filters"), "FFT"));
        double[] grams = Np.times(filtered, scale);
        int target = statTarget(settings);
        AnalysisCurves.AxisPsd ap = statPsdAxis("PIEZO", raw, fs, opts, "g", target);
        if (ap.used() < 1 || ap.freq().length < 2) throw new DspError("PIEZO: PSD 구간 부족");
        double df = ap.freq()[1] - ap.freq()[0];
        double[] vel = velocityPsd(ap.freq(), ap.density());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("sample_rate", Py.roundInt(fs));
        out.put("sample_count", raw.length);
        out.put("g_per_lsb", scale);
        out.put("rms", Math.sqrt(Np.mean(Np.square(grams))));
        out.put("peak", Np.maxAbs(grams));
        out.put("srss", Math.sqrt(Math.max(0.0, Np.sum(ap.density()) * df)));
        out.put("srss_mms", Math.sqrt(Math.max(0.0, Np.sum(vel) * df)));
        out.put("x_mms", null);
        out.put("y_mms", null);
        out.put("z_mms", null);
        return out;
    }
}
