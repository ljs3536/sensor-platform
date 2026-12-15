package com.sensorplatform.stats;

import com.sensorplatform.support.Values;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 진동 통계 기준(stat_profile.settings) 한 줄 설명. compute-ai settings_schema.stat_profile_summary와 같은 형식.
 * 목록 화면이 compute-ai 장애 중에도 기준 설명을 보여주도록 Spring에서 만든다(계산·검증은 하지 않음).
 */
public final class StatProfileSummary {

    private StatProfileSummary() {}

    public static String summary(Map<String, Object> s) {
        if (s == null) return "(읽을 수 없는 기준)";
        try {
            Map<String, Object> f = Values.asMap(s.get("filters"));
            Map<String, Object> hpf = Values.asMap(f.get("hpf"));
            Map<String, Object> lpf = Values.asMap(f.get("lpf"));
            Map<String, Object> notch = Values.asMap(f.get("notch"));
            List<String> parts = new ArrayList<>();
            parts.add(Values.bool(hpf.get("on"), false) ? "HPF " + g(hpf.get("hz")) + "Hz" : "HPF 끔");
            parts.add(Values.bool(lpf.get("on"), false) ? "LPF " + g(lpf.get("hz")) + "Hz" : "LPF 끔");
            if (notch != null && Values.bool(notch.get("on"), false)) {
                Double w = Values.toDouble(notch.get("width"));
                parts.add("Notch " + g(notch.get("hz")) + "±" + g(w == null ? null : w / 2) + "Hz");
            }
            Map<String, Object> c = Values.asMap(s.get("correction"));
            List<String> fix = new ArrayList<>();
            if (c != null && Values.bool(c.get("frequency_enabled"), false)) fix.add("주파수");
            if (c != null && Values.bool(c.get("sensitivity_enabled"), false)) fix.add("감도");
            parts.add(fix.isEmpty() ? "보정 끔" : "보정 " + String.join("·", fix));
            parts.add("g/LSB " + String.format("%.6g", Values.toDouble(s.get("g_per_lsb"))).replaceAll("\\.?0+(e|$)", "$1"));
            Map<String, Object> p = Values.asMap(s.get("piezo"));
            if (p != null) {
                parts.add("PIEZO " + g(p.get("vmax")) + "V/" + g(p.get("amax")) + "·" + g(p.get("sensitivity")) + "mV/g");
            }
            Map<String, Object> w = Values.asMap(s.get("window"));
            Map<String, Object> psd = Values.asMap(s.get("psd"));
            parts.add(Values.str(w.get("name")) + " · N=" + Values.str(psd.get("segment")));
            return String.join(" · ", parts);
        } catch (RuntimeException ex) {
            return "(읽을 수 없는 기준)";
        }
    }

    /** Python '%g'와 비슷한 짧은 숫자 표기. */
    static String g(Object v) {
        Double d = Values.toDouble(v);
        if (d == null) return "?";
        if (d == Math.rint(d) && Math.abs(d) < 1e15) return String.valueOf(d.longValue());
        String s = String.format("%.6g", d);
        return s.contains("e") ? s : s.replaceAll("0+$", "").replaceAll("\\.$", "");
    }
}
