package com.sensorplatform.dsp;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 계산 설정 기본값·검증 단일 출처 (compute {@code settings_schema.py} 이식).
 * Spring 이 {@code app_setting} / {@code stat_profile} 에 저장하기 전에 호출한다.
 */
public final class SettingsSchema {

    private SettingsSchema() {}

    public static final List<String> KINDS = List.of("mems_correction", "mems_lsb_scale", "ultrasonic_db", "stat_profile");

    /** 유한 실수 + 하한(low_open 이면 개구간)·상한 검증. */
    static double number(Object value, String name, Double low, Double high, boolean lowOpen) {
        double n;
        try {
            n = Py.toFloat(value);
        } catch (DspError ex) {
            throw new DspError(name + ": 숫자가 필요합니다");
        }
        if (!Double.isFinite(n)) throw new DspError(name + ": 숫자가 필요합니다");
        if (low != null && (lowOpen ? n <= low : n < low)) {
            throw new DspError(name + ": " + Py.g(low) + (lowOpen ? "보다 커야" : " 이상이어야") + " 합니다");
        }
        if (high != null && n > high) throw new DspError(name + ": " + Py.g(high) + " 이하여야 합니다");
        return n;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> dictOrEmpty(Object v) {
        return v instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }

    /** 통계 기준 검증 + 누락 항목은 현재 기본값으로 채움. */
    public static Map<String, Object> validateStatProfile(Object rawIn, DspSettings s) {
        Map<String, Object> raw = dictOrEmpty(rawIn);
        // 1) HPF / LPF / Notch
        Map<String, Object> filtersIn = dictOrEmpty(raw.get("filters"));
        Map<String, Object> filters = new LinkedHashMap<>();
        Map<String, String> labels = Map.of("hpf", "HPF", "lpf", "LPF", "notch", "Notch");
        for (Map.Entry<String, Object> e : VibrationEngine.defaultStatFilters().entrySet()) {
            String key = e.getKey();
            Map<String, Object> item = new LinkedHashMap<>(Opts.map(e.getValue()));
            Object over = filtersIn.get(key);
            if (Py.truthy(over)) {
                if (!(over instanceof Map<?, ?>)) throw new DspError(labels.get(key) + " 필터 형식이 올바르지 않습니다");
                item.putAll(Opts.map(over));
            }
            String label = labels.get(key);
            Map<String, Object> clean = new LinkedHashMap<>();
            clean.put("on", Py.truthy(item.get("on")));
            clean.put("hz", number(item.get("hz"), label + " 주파수", 0.0, null, true));
            if (key.equals("notch")) {
                clean.put("width", number(item.get("width"), "Notch 폭", 0.0, null, true));
            } else {
                clean.put("order", (long) number(item.get("order"), label + " 차수", 1.0, 12.0, false));
            }
            filters.put(key, clean);
        }
        Map<String, Object> hpf = Opts.map(filters.get("hpf"));
        Map<String, Object> lpf = Opts.map(filters.get("lpf"));
        if ((Boolean) hpf.get("on") && (Boolean) lpf.get("on") && (Double) hpf.get("hz") >= (Double) lpf.get("hz")) {
            throw new DspError("HPF 주파수는 LPF 주파수보다 작아야 합니다");
        }
        // 2) 창 함수 · Welch PSD
        Map<String, Object> window = dictOrEmpty(raw.get("window"));
        String name = (Py.truthy(window.get("name")) ? Py.str(window.get("name")) : "Blackman").strip();
        if (!SignalProc.FFT_WINDOWS.contains(name)) {
            throw new DspError("Window는 " + String.join(", ", SignalProc.FFT_WINDOWS) + " 중 하나여야 합니다");
        }
        Map<String, Object> psd = new LinkedHashMap<>(VibrationEngine.defaultStatPsd());
        psd.putAll(dictOrEmpty(raw.get("psd")));
        psd.put("segment", (Py.truthy(psd.get("segment")) ? Py.str(psd.get("segment")) : "전체").strip());
        if (!SignalProc.PSD_SEGMENTS.contains((String) psd.get("segment"))) {
            throw new DspError("PSD 구간 N은 " + String.join(", ", SignalProc.PSD_SEGMENTS) + " 중 하나여야 합니다");
        }
        psd.put("overlap", number(psd.get("overlap"), "Overlap", 0.0, 95.0, false));
        psd.put("target", (long) number(psd.get("target"), "평균 목표 구간", 1.0, 100000.0, false));
        // 3) PIEZO 환산 · MEMS
        Map<String, Object> piezoIn = new LinkedHashMap<>(VibrationEngine.defaultStatPiezo());
        piezoIn.putAll(dictOrEmpty(raw.get("piezo")));
        Map<String, Object> piezo = new LinkedHashMap<>();
        piezo.put("vmax", number(piezoIn.get("vmax"), "PIEZO Vmax", 0.0, null, true));
        piezo.put("amax", number(piezoIn.get("amax"), "PIEZO Amax", 0.0, null, true));
        piezo.put("sensitivity", number(piezoIn.get("sensitivity"), "PIEZO 감도", 0.0, null, true));
        Object correctionRaw = raw.get("correction") instanceof Map<?, ?> ? raw.get("correction") : s.memsCorrection();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("piezo", piezo);
        out.put("g_per_lsb", number(raw.containsKey("g_per_lsb") ? raw.get("g_per_lsb") : s.gPerLsb(), "g/LSB", 0.0, 10.0, true));
        out.put("correction", Mems.validate(correctionRaw));
        out.put("filters", filters);
        out.put("window", Opts.of("name", name,
            "beta", number(window.containsKey("beta") ? window.get("beta") : 8.6, "Kaiser β", 0.0, 100.0, false)));
        out.put("psd", psd);
        return out;
    }

    // ---------------------------------------------------------------- 요약
    private static Object key(Object m, String k) {
        if (!(m instanceof Map<?, ?> map) || !map.containsKey(k)) throw new DspError("KeyError: " + k);
        return map.get(k);
    }

    /** {@code format(x, "g")} — 숫자(bool 포함)만 허용. */
    private static String gNum(Object v, int p) {
        if (v instanceof Boolean b) return Py.g(b ? 1 : 0, p);
        if (v instanceof Number n) return Py.g(n.doubleValue(), p);
        throw new DspError("TypeError");
    }

    private static double numOf(Object v) {
        if (v instanceof Boolean b) return b ? 1 : 0;
        if (v instanceof Number n) return n.doubleValue();
        throw new DspError("TypeError");
    }

    /** 통계 기준 한 줄 요약 ('HPF 10Hz · LPF 1000Hz · …'). 읽을 수 없으면 "(읽을 수 없는 기준)". */
    public static String statProfileSummary(Object settings) {
        try {
            Object f = key(settings, "filters");
            Object hpf = key(f, "hpf");
            Object lpf = key(f, "lpf");
            List<String> parts = new ArrayList<>();
            parts.add(Py.truthy(key(hpf, "on")) ? "HPF " + gNum(key(hpf, "hz"), 6) + "Hz" : "HPF 끔");
            parts.add(Py.truthy(key(lpf, "on")) ? "LPF " + gNum(key(lpf, "hz"), 6) + "Hz" : "LPF 끔");
            Object notch = key(f, "notch");
            if (Py.truthy(key(notch, "on"))) {
                parts.add("Notch " + gNum(key(notch, "hz"), 6) + "±" + Py.g(numOf(key(notch, "width")) / 2) + "Hz");
            }
            Object c = key(settings, "correction");
            List<String> fix = new ArrayList<>();
            if (Py.truthy(key(c, "frequency_enabled"))) fix.add("주파수");
            if (Py.truthy(key(c, "sensitivity_enabled"))) fix.add("감도");
            parts.add(fix.isEmpty() ? "보정 끔" : "보정 " + String.join("·", fix));
            parts.add("g/LSB " + Py.g(Py.toFloat(key(settings, "g_per_lsb")), 6));
            Object p = ((Map<?, ?>) settings).get("piezo");
            if (!Py.truthy(p)) p = VibrationEngine.defaultStatPiezo();
            parts.add("PIEZO " + gNum(key(p, "vmax"), 6) + "V/" + gNum(key(p, "amax"), 6) + "·" + gNum(key(p, "sensitivity"), 6) + "mV/g");
            parts.add(Py.str(key(key(settings, "window"), "name")) + " · N=" + Py.str(key(key(settings, "psd"), "segment")));
            return String.join(" · ", parts);
        } catch (RuntimeException ex) {
            return "(읽을 수 없는 기준)";
        }
    }

    /** kind 별 검증 → 그대로 저장할 정리된 값. */
    public static Map<String, Object> validate(String kind, Object value, DspSettings s) {
        switch (kind == null ? "" : kind) {
            case "mems_correction":
                return Mems.validate(value instanceof Map<?, ?> ? value : Map.of());
            case "mems_lsb_scale":
                return Opts.of("g_per_lsb", number(dictOrEmpty(value).get("g_per_lsb"), "g/LSB", 0.0, 10.0, true));
            case "ultrasonic_db":
                return UltrasonicDb.clean(value instanceof Map<?, ?> ? value : Map.of()).toMap();
            case "stat_profile":
                return validateStatProfile(value, s);
            default:
                throw new DspError("kind는 " + String.join(", ", KINDS) + " 중 하나여야 합니다");
        }
    }

    /** 분석 화면·설정 화면 기본값 (현재 저장값 반영). */
    public static Map<String, Object> defaults(DspSettings s) {
        UltrasonicDb.Config us = s.ultrasonicDb();
        Map<String, Object> stat = VibrationEngine.defaultStatProfileSettings(s);
        return Opts.of(
            "analysis", VibrationEngine.defaultAnalysisOptions(s),
            "mems", Opts.of(
                "correction", s.memsCorrection(),
                "g_per_lsb", s.gPerLsb(),
                "factoryCorrection", Mems.defaults(),
                "factoryGPerLsb", Mems.DEFAULT_G_PER_LSB),
            "ultrasonicDb", Opts.of(
                "config", us.toMap(),
                "factory", UltrasonicDb.defaultConfig().toMap(),
                "formula", UltrasonicDb.describe(us),
                "unit", UltrasonicDb.UNIT_LABEL),
            "statProfile", Opts.of(
                "defaults", stat,
                "summary", statProfileSummary(stat),
                "windows", new ArrayList<>(SignalProc.FFT_WINDOWS),
                "segments", new ArrayList<>(SignalProc.PSD_SEGMENTS)),
            "options", Opts.of(
                "windows", new ArrayList<>(SignalProc.FFT_WINDOWS),
                "windowCorrections", new ArrayList<>(SignalProc.WINDOW_CORRECTIONS),
                "psdSegments", new ArrayList<>(SignalProc.PSD_SEGMENTS)));
    }
}
