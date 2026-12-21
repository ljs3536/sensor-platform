package com.sensorplatform.dsp;

import static org.junit.jupiter.api.Assertions.fail;

import com.fasterxml.jackson.core.json.JsonReadFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

/**
 * Python compute DSP ↔ Java {@code com.sensorplatform.dsp} 골든 교차 검증 (Phase D1).
 * <p>
 * 골든: {@code sensor-compute-ai/tests/make_dsp_golden.py} 가 만든 {@code golden/dsp_*.json.gz}.
 * 허용오차: 수치 배열은 |a−b| ≤ 1e-9·max|배열| (+ 6자리 반올림·12유효숫자 양자 1칸),
 * 정수(판정·빈·개수·인덱스)와 문자열의 숫자 아닌 부분은 정확히 같아야 한다.
 */
class DspGoldenTest {

    static final ObjectMapper JSON = JsonMapper.builder().enable(JsonReadFeature.ALLOW_NON_NUMERIC_NUMBERS).build();
    static final double REL = 1e-9;
    static final double NOISE = 1e-9;
    /** 비교한 실수 개수와 (배열 최대값 대비) 최대 상대 오차. */
    static final java.util.concurrent.atomic.AtomicLong COMPARED = new java.util.concurrent.atomic.AtomicLong();
    static volatile double maxRel = 0;
    static volatile String maxRelAt = "";

    @org.junit.jupiter.api.AfterAll
    static void summary() {
        System.out.println("[DSP golden] 비교 실수 " + COMPARED.get() + "개, 최대 상대오차 " + maxRel + " @ " + maxRelAt);
    }

    /** 비교기가 1e-7 수준 차이·정수 1 차이·문구 차이를 실제로 잡는지 확인. */
    @org.junit.jupiter.api.Test
    void comparatorDetectsDrift() throws IOException {
        JsonNode e = JSON.readTree("{\"y\":[1.0,2.0,1000.0],\"bin\":3,\"t\":\"피크 12.50 Hz\"}");
        String[] bad = {
            "{\"y\":[1.0,2.0001,1000.0],\"bin\":3,\"t\":\"피크 12.50 Hz\"}",
            "{\"y\":[1.0,2.0,1000.0],\"bin\":4,\"t\":\"피크 12.50 Hz\"}",
            "{\"y\":[1.0,2.0,1000.0],\"bin\":3,\"t\":\"피크 12.53 Hz\"}",
            "{\"y\":[1.0,2.0,1000.0],\"bin\":3,\"t\":\"피크 12.50 kHz\"}",
            "{\"y\":[1.0,2.0],\"bin\":3,\"t\":\"피크 12.50 Hz\"}",
        };
        for (String b : bad) {
            if (ResultDiff.compare(e, JSON.readTree(b), Set.of()).same()) fail("차이를 못 잡음: " + b);
        }
        ResultDiff ok = ResultDiff.compare(e, JSON.readTree("{\"y\":[1.0000000000001,2.0,1000.0],\"bin\":3,\"t\":\"피크 12.50 Hz\"}"), Set.of());
        if (!ok.same()) fail("허용오차 안인데 차이로 봄: " + ok.diffs());
    }

    // ---------------------------------------------------------------- 로딩
    static JsonNode load(String name) throws IOException {
        try (InputStream in = DspGoldenTest.class.getResourceAsStream("/golden/dsp_" + name + ".json.gz")) {
            if (in == null) throw new IllegalStateException("골든 없음: " + name);
            return JSON.readTree(new GZIPInputStream(in));
        }
    }

    /** JSON → Java 기본형 (Map/List/Integer/Long/Double/String/Boolean/null, {"$dt"} → LocalDateTime). */
    static Object plain(JsonNode n) {
        if (n == null || n.isNull()) return null;
        if (n.isObject()) {
            if (n.size() == 1 && n.has("$dt")) return LocalDateTime.parse(n.get("$dt").asText());
            Map<String, Object> m = new LinkedHashMap<>();
            n.fields().forEachRemaining(e -> m.put(e.getKey(), plain(e.getValue())));
            return m;
        }
        if (n.isArray()) {
            List<Object> l = new ArrayList<>();
            n.forEach(x -> l.add(plain(x)));
            return l;
        }
        if (n.isIntegralNumber()) return n.canConvertToInt() ? (Object) n.intValue() : (Object) n.longValue();
        if (n.isNumber()) return n.doubleValue();
        if (n.isBoolean()) return n.booleanValue();
        return n.asText();
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> map(Object o) {
        return (Map<String, Object>) o;
    }

    @SuppressWarnings("unchecked")
    static List<Object> list(Object o) {
        return (List<Object>) o;
    }

    static double[] doubles(Object o) {
        List<Object> l = list(o);
        double[] d = new double[l.size()];
        for (int i = 0; i < d.length; i++) d[i] = ((Number) l.get(i)).doubleValue();
        return d;
    }

    static List<List<Long>> groups(Object o) {
        List<List<Long>> out = new ArrayList<>();
        for (Object g : list(o)) {
            List<Long> ids = new ArrayList<>();
            for (Object i : list(g)) ids.add(((Number) i).longValue());
            out.add(ids);
        }
        return out;
    }

    /** packet 매퍼 흉내: id 집합 → received_at, id 순. */
    static List<Map<String, Object>> fetch(List<Map<String, Object>> rows, Iterable<Long> ids) {
        Set<Long> want = new HashSet<>();
        ids.forEach(want::add);
        List<Map<String, Object>> got = new ArrayList<>();
        for (Map<String, Object> r : rows) if (want.contains(((Number) r.get("id")).longValue())) got.add(r);
        got.sort(Comparator.<Map<String, Object>, LocalDateTime>comparing(r -> (LocalDateTime) r.get("received_at"))
            .thenComparingLong(r -> ((Number) r.get("id")).longValue()));
        return got;
    }

    static Map<String, DspSettings> settingsOf(JsonNode root) {
        Map<String, DspSettings> out = new LinkedHashMap<>();
        if (!root.has("settings")) return out;
        root.get("settings").fields().forEachRemaining(e -> {
            Map<String, Object> saved = map(plain(e.getValue().get("saved")));
            Map<String, Object> limits = map(plain(e.getValue().get("limits")));
            out.put(e.getKey(), DspSettings.fromSaved(saved::get, limits::get));
        });
        return out;
    }

    // ---------------------------------------------------------------- 실행
    static Object exec(String fn, Map<String, Object> a, DspSettings s, List<Map<String, Object>> rows) throws IOException {
        switch (fn) {
            case "vibration_packets": {
                List<List<Long>> g = VibrationEngine.groupsOf(null, groups(a.get("groups")));
                return VibrationEngine.computeVibrationPackets(g, ((Number) a.get("index")).intValue(),
                    fetch(rows, VibrationEngine.flatIds("ifft".equals(a.get("mode"))
                        ? List.of(g.get(Math.max(0, Math.min(g.size() - 1, ((Number) a.get("index")).intValue())))) : g)),
                    a.get("options"), (String) a.get("mode"), s);
            }
            case "vibration_frames": {
                List<Map<String, Object>> frames = new ArrayList<>();
                for (Object f : list(a.get("frames"))) frames.add(map(f));
                return VibrationEngine.computeFromFrames((String) a.get("sensor"), frames, a.get("options"), (String) a.get("mode"),
                    (String) a.get("device"), s);
            }
            case "velocity_history": {
                List<List<Long>> g = VibrationEngine.groupsOf(null, groups(a.get("groups")));
                return VibrationEngine.computeVelocityHistory(g, fetch(rows, VibrationEngine.flatIds(g)), a.get("options"), s);
            }
            case "export": {
                List<List<Long>> g = VibrationEngine.groupsOf(null, groups(a.get("groups")));
                VibrationEngine.Loaded l = VibrationEngine.loadPackets(g, fetch(rows, VibrationEngine.flatIds(g)));
                AnalysisExport.Result r = AnalysisExport.exportZip(l.sensorType(), l.packets(),
                    VibrationEngine.resolveOptions(a.get("options"), s), l.device(), s.limitLookup());
                Map<String, Object> files = new LinkedHashMap<>();
                try (ZipInputStream z = new ZipInputStream(new ByteArrayInputStream(r.data()), StandardCharsets.UTF_8)) {
                    for (ZipEntry e; (e = z.getNextEntry()) != null; ) files.put(e.getName(), new String(z.readAllBytes(), StandardCharsets.UTF_8));
                }
                return Opts.of("meta", r.meta(), "files", files, "order", new ArrayList<>(files.keySet()));
            }
            case "ultrasonic_packets": {
                List<Long> ids = new ArrayList<>();
                for (Object i : list(a.get("ids"))) ids.add(((Number) i).longValue());
                return VibrationEngine.computeUltrasonicPackets(fetch(rows, ids), s.ultrasonicDb());
            }
            case "ultra_hash":
                return HourlyStats.ultraConfigHash(s.ultrasonicDb());
            case "ultra_metrics":
                return HourlyStats.ultrasonicPacketMetrics(a.get("hex"), s.ultrasonicDb());
            case "ultra_hour": {
                List<Map<String, Object>> rs = new ArrayList<>();
                for (Object r : list(a.get("rows"))) rs.add(map(r));
                return HourlyStats.aggregateUltrasonicHour((String) a.get("mac"), (String) a.get("hour"), rs, s.ultrasonicDb());
            }
            case "vibe_hour": {
                List<Map<String, Object>> rs = new ArrayList<>();
                for (Object r : list(a.get("rows"))) rs.add(new LinkedHashMap<>(map(r)));
                return HourlyStats.aggregateVibrationHour(((Number) a.get("profile_id")).longValue(), (String) a.get("mac"),
                    (String) a.get("sensor_type"), (String) a.get("hour"), rs, map(a.get("profile")));
            }
            case "defaults":
                return SettingsSchema.defaults(s);
            case "analysis_defaults":
                return VibrationEngine.defaultAnalysisOptions(s);
            case "validate":
                return SettingsSchema.validate((String) a.get("kind"), a.get("value"), s);
            case "summary":
                return SettingsSchema.statProfileSummary(a.get("settings"));
            case "format": {
                double x = ((Number) a.get("x")).doubleValue();
                Map<String, Object> m = Opts.of("g", Py.g(x), "g6", Py.g(x, 6), "g9", Py.g(x, 9), "g12", Py.g(x, 12),
                    "f2", Py.f(x, 2), "f3", Py.f(x, 3), "e2", Py.e(x, 2), "repr", Py.repr(x));
                if (Double.isFinite(x)) {
                    m.put("round6", Py.round(x, 6));
                    m.put("round2", Py.round(x, 2));
                    m.put("round0", Py.roundInt(x));
                }
                return m;
            }
            case "float":
                return Py.parseFloat((String) a.get("s"));
            case "rate":
                return Decode.normalizeSampleRate((String) a.get("kind"), a.get("value"), "ADXL".equals(a.get("kind")) ? 3200.0 : 25600.0);
            case "decode_vib": {
                Decode.Vib v = Decode.decodeVibrationHex((String) a.get("kind"), a.get("hex"), a.get("rate"), a.get("count"),
                    (Boolean) a.get("newProtocol"));
                return Opts.of("samples", v.samples(), "fs", v.fs());
            }
            case "decode_ultra": {
                Decode.Ultra u = Decode.decodeUltrasonicHex(a.get("hex"));
                return Opts.of("amp", u.amp(), "freq", u.freqKhz(), "meta", u.meta());
            }
            case "adxl_sets": {
                List<Map<String, Object>> rs = new ArrayList<>();
                for (Object r : list(a.get("rows"))) rs.add(map(r));
                List<Object> out = new ArrayList<>();
                for (Map<String, Map<String, Object>> st : Decode.groupAdxlCompleteSets(rs)) {
                    out.add(List.of(st.get("X").get("id"), st.get("Y").get("id"), st.get("Z").get("id")));
                }
                return out;
            }
            case "window":
                return SignalProc.fftWindow(((Number) a.get("n")).intValue(), (String) a.get("name"), ((Number) a.get("beta")).doubleValue());
            case "fft_peak": {
                SignalProc.Spectrum sp = SignalProc.fftPeak(doubles(a.get("x")), ((Number) a.get("fs")).doubleValue(), (String) a.get("window"),
                    a.get("n") == null ? null : ((Number) a.get("n")).intValue(), ((Number) a.get("beta")).doubleValue(), (String) a.get("correction"));
                return Opts.of("freq", sp.freq(), "amp", sp.amp());
            }
            case "welch": {
                SignalProc.Psd p = SignalProc.welchPacketPsd(doubles(a.get("x")), ((Number) a.get("fs")).doubleValue(), (String) a.get("window"),
                    a.get("segment") == null ? null : ((Number) a.get("segment")).intValue(), ((Number) a.get("overlap")).doubleValue(), 8.6,
                    a.get("max") == null ? null : ((Number) a.get("max")).intValue());
                return Opts.of("freq", p.freq(), "power", p.power(), "used", p.used());
            }
            case "filter": {
                Map<String, Object> sp = map(a.get("spec"));
                Double lp = Double.valueOf(3000.0);
                if (sp.containsKey("lp_cutoff")) lp = sp.get("lp_cutoff") == null ? null : Double.valueOf(Py.toFloat(sp.get("lp_cutoff")));
                SignalProc.FilterSpec f = new SignalProc.FilterSpec(
                    Py.truthy(sp.get("hpf")), Py.num(sp.get("hp_cutoff"), 10.0), (int) Py.num(sp.get("hp_order"), 4),
                    Py.truthy(sp.get("lpf")), lp,
                    (int) Py.num(sp.get("lp_order"), 4), Py.truthy(sp.get("notch")), Py.num(sp.get("notch_center"), 975.0),
                    Py.num(sp.get("notch_width"), 20.0));
                return SignalProc.spectralFilter(doubles(a.get("x")), ((Number) a.get("fs")).doubleValue(), f);
            }
            default:
                throw new IllegalArgumentException("알 수 없는 fn: " + fn);
        }
    }

    // ---------------------------------------------------------------- 테스트 생성
    @TestFactory
    Stream<DynamicTest> primitives() throws IOException {
        return cases("primitives");
    }

    @TestFactory
    Stream<DynamicTest> schema() throws IOException {
        return cases("schema");
    }

    @TestFactory
    Stream<DynamicTest> stats() throws IOException {
        return cases("stats");
    }

    @TestFactory
    Stream<DynamicTest> vibration() throws IOException {
        return cases("vibration");
    }

    Stream<DynamicTest> cases(String file) throws IOException {
        JsonNode root = load(file);
        Map<String, DspSettings> settings = settingsOf(root);
        List<Map<String, Object>> rows = new ArrayList<>();
        if (root.has("rows")) for (Object r : list(plain(root.get("rows")))) rows.add(map(r));
        List<DynamicTest> tests = new ArrayList<>();
        for (JsonNode c : root.get("cases")) {
            String name = c.get("name").asText();
            tests.add(DynamicTest.dynamicTest(name, () -> check(c, settings, rows)));
        }
        return tests.stream();
    }

    /** 회전부품 고조파 추정은 Java에서 없앤 기능이라, Python 골든에 남아 있는 그 항목만 빼고 비교한다. */
    static JsonNode withoutRotation(JsonNode expected) {
        if (expected instanceof ObjectNode o) {
            o.remove("rotation");
            for (JsonNode adxl : List.of(o.path("adxl"), o.path("analysis").path("adxl"))) {
                if (adxl instanceof ObjectNode a) a.remove(List.of("rpm", "rot_axis", "rot_type"));
            }
        }
        return expected;
    }

    static void check(JsonNode c, Map<String, DspSettings> settings, List<Map<String, Object>> rows) throws IOException {
        String fn = c.get("fn").asText();
        DspSettings s = settings.getOrDefault(c.path("settings").asText("factory"), DspSettings.factory());
        Map<String, Object> args = map(plain(c.get("args")));
        Object actual;
        try {
            actual = exec(fn, args, s, rows);
        } catch (DspError ex) {
            if (c.has("error")) {
                if (!c.get("error").asText().equals(ex.getMessage())) {
                    fail("오류 문구 불일치\n  py:   " + c.get("error").asText() + "\n  java: " + ex.getMessage());
                }
                return;
            }
            throw new AssertionError("Java 오류(Python 정상): " + ex.getMessage(), ex);
        }
        if (c.has("error")) fail("Python 오류인데 Java 정상: " + c.get("error").asText());
        JsonNode got = JSON.valueToTree(actual);
        ResultDiff cmp = new ResultDiff("format".equals(fn) || "float".equals(fn) || "ultra_hash".equals(fn), Set.of());
        cmp.node(withoutRotation(c.get("out")), got, "", 0.0);
        COMPARED.addAndGet(cmp.compared());
        synchronized (DspGoldenTest.class) {
            if (cmp.maxRel() > maxRel) {
                maxRel = cmp.maxRel();
                maxRelAt = c.get("name").asText() + cmp.maxRelAt();
            }
        }
        List<String> diffs = cmp.diffs();
        if (!diffs.isEmpty()) {
            fail(diffs.size() + "건 불일치:\n  " + String.join("\n  ", diffs.subList(0, Math.min(15, diffs.size()))));
        }
    }
}
