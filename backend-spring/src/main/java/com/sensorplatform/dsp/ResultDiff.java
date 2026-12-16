package com.sensorplatform.dsp;

import com.fasterxml.jackson.core.json.JsonReadFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * 두 계산 결과(JSON 트리)의 허용오차 비교 (Phase D1 골든 교차 테스트 · D2 병행 비교 공용).
 * <ul>
 *   <li>수치 배열: |a−b| ≤ 1e-9 × max|배열| (+ 6자리 반올림·12유효숫자 서식 1칸)</li>
 *   <li>정수(판정·빈·개수·인덱스)·불리언·키 집합: 정확히 같아야 함</li>
 *   <li>문자열: 같거나, 숫자 아닌 부분이 같고 숫자가 상대 1e-6(또는 출력 자릿수 1칸) 안</li>
 *   <li>CSV(ZIP 내보내기): 열 단위 배열 허용오차, {@code contentBase64} 는 풀어서 파일별 비교</li>
 * </ul>
 * 차이 메시지의 {@code py}는 기준(compute·골든), {@code java}는 비교 대상이다.
 */
public final class ResultDiff {

    static final ObjectMapper JSON = JsonMapper.builder().enable(JsonReadFeature.ALLOW_NON_NUMERIC_NUMBERS).build();
    public static final double REL = 1e-9;
    public static final double NOISE = 1e-9;
    private static final int MAX_DIFFS = 200;

    private final List<String> diffs = new ArrayList<>();
    private final boolean exact;
    private final Set<String> ignoreKeys;
    private long compared;
    private double maxRel;
    private String maxRelAt = "";

    /**
     * @param exact      숫자·문자열을 허용오차 없이 비교(서식 검사용)
     * @param ignoreKeys 비교에서 뺄 키(예: 생성 시각이 들어간 파일명)
     */
    public ResultDiff(boolean exact, Set<String> ignoreKeys) {
        this.exact = exact;
        this.ignoreKeys = ignoreKeys == null ? Set.of() : ignoreKeys;
    }

    /** 기준과 대상을 비교해 차이 목록(최대 200건)을 돌려준다. */
    public static ResultDiff compare(JsonNode expected, JsonNode actual, Set<String> ignoreKeys) {
        ResultDiff d = new ResultDiff(false, ignoreKeys);
        d.node(expected, actual, "", 0.0);
        return d;
    }

    public List<String> diffs() {
        return diffs;
    }

    public boolean same() {
        return diffs.isEmpty();
    }

    /** 비교한 실수 개수. */
    public long compared() {
        return compared;
    }

    /** 허용오차 계산 기준 대비 최대 상대 차이와 그 위치. */
    public double maxRel() {
        return maxRel;
    }

    public String maxRelAt() {
        return maxRelAt;
    }

    /** ZIP Base64 → {파일명: 내용} 객체. */
    static JsonNode unzip(String base64) {
        ObjectNode files = JSON.createObjectNode();
        try (ZipInputStream z = new ZipInputStream(new ByteArrayInputStream(Base64.getDecoder().decode(base64)), StandardCharsets.UTF_8)) {
            for (ZipEntry en; (en = z.getNextEntry()) != null; ) {
                files.put(en.getName(), new String(z.readAllBytes(), StandardCharsets.UTF_8));
            }
        } catch (IOException | IllegalArgumentException ex) {
            files.put("$error", String.valueOf(ex.getMessage()));
        }
        return files;
    }

    static final Pattern NUM = Pattern.compile("[-+]?(?:\\d+\\.?\\d*|\\.\\d+)(?:[eE][-+]?\\d+)?");


    private void add(String path, String msg) {
        if (diffs.size() < MAX_DIFFS) diffs.add(path + ": " + msg);
    }

    /** 반올림 양자: 6자리(작은 값은 유효 6자리) 반올림과 12 유효숫자 서식 1칸. */
    static double quantum(double e) {
        double a = Math.abs(e);
        if (a == 0 || !Double.isFinite(a)) return 0;
        int mag = (int) Math.floor(Math.log10(a));
        double y = Math.pow(10, -Math.max(6, 6 - mag));
        double x = Math.pow(10, mag - 11);
        return 1.01 * Math.max(y, x);
    }

    static double scaleOf(JsonNode arr) {
        double m = 0;
        for (JsonNode v : arr) if (v.isNumber() && Double.isFinite(v.doubleValue())) m = Math.max(m, Math.abs(v.doubleValue()));
        return m;
    }

    public void node(JsonNode e, JsonNode a, String path, double scale) {
        if (e == null || e.isNull()) {
            if (a != null && !a.isNull()) add(path, "py=null java=" + a);
            return;
        }
        if (a == null || a.isNull()) {
            add(path, "java=null py=" + abbreviate(e));
            return;
        }
        if (e.isNumber()) {
            number(e, a, path, scale);
        } else if (e.isTextual()) {
            if (!a.isTextual()) {
                add(path, "java 비문자열 " + abbreviate(a));
                return;
            }
            text(e.asText(), a.asText(), path);
        } else if (e.isBoolean()) {
            if (!a.isBoolean() || a.booleanValue() != e.booleanValue()) add(path, "py=" + e + " java=" + a);
        } else if (e.isArray()) {
            if (!a.isArray()) {
                add(path, "java 비배열 " + abbreviate(a));
                return;
            }
            if (e.size() != a.size()) {
                add(path, "길이 py=" + e.size() + " java=" + a.size());
                return;
            }
            double sc = scaleOf(e);
            if (sc < NOISE && scaleOf(a) < NOISE && sc > 0) return; // 반올림 잡음 배열(IFFT 복원 오차 등)
            for (int i = 0; i < e.size(); i++) node(e.get(i), a.get(i), path + "[" + i + "]", sc);
        } else if (e.isObject()) {
            if (!a.isObject()) {
                add(path, "java 비객체 " + abbreviate(a));
                return;
            }
            Set<String> ek = new java.util.TreeSet<>();
            e.fieldNames().forEachRemaining(ek::add);
            Set<String> ak = new java.util.TreeSet<>();
            a.fieldNames().forEachRemaining(ak::add);
            if (!ek.equals(ak)) {
                Set<String> miss = new java.util.TreeSet<>(ek);
                miss.removeAll(ak);
                Set<String> extra = new java.util.TreeSet<>(ak);
                extra.removeAll(ek);
                add(path, "키 불일치 java누락=" + miss + " java추가=" + extra);
            }
            for (Iterator<String> it = e.fieldNames(); it.hasNext(); ) {
                String k = it.next();
                if (!a.has(k)) continue;
                if (ignoreKeys.contains(k)) continue;
                if (k.equals("contentBase64") && e.get(k).isTextual() && a.get(k).isTextual()) {
                    node(unzip(e.get(k).asText()), unzip(a.get(k).asText()), path + "/files", 0);
                } else if (path.endsWith("files") && k.endsWith(".csv")) {
                    csv(e.get(k).asText(), a.get(k).asText(), path + "/" + k);
                } else if (k.equals("analysis_settings.json")) {
                    try {
                        node(JSON.readTree(e.get(k).asText()), JSON.readTree(a.get(k).asText()), path + "/" + k, 0);
                    } catch (IOException ex) {
                        add(path + "/" + k, "JSON 파싱 실패 " + ex.getMessage());
                    }
                } else {
                    node(e.get(k), a.get(k), path + "/" + k, 0);
                }
            }
        }
    }

    private void number(JsonNode e, JsonNode a, String path, double scale) {
        if (!a.isNumber()) {
            add(path, "java 비숫자 " + abbreviate(a) + " py=" + e);
            return;
        }
        double ev = e.doubleValue();
        double av = a.doubleValue();
        if (Double.isNaN(ev) || Double.isNaN(av)) {
            if (!(Double.isNaN(ev) && Double.isNaN(av))) add(path, "NaN py=" + ev + " java=" + av);
            return;
        }
        if (e.isIntegralNumber() || exact) {
            if (ev != av) add(path, "정수/정확 py=" + e + " java=" + a);
            return;
        }
        compared++;
        if (ev == av) return;
        if (scale == 0 && Math.abs(ev) < 1e-11 && Math.abs(av) < 1e-11) return; // 스칼라 반올림 잡음(IFFT 잔류 허수 등)
        double rel = Math.abs(ev - av) / Math.max(scale, Math.abs(ev));
        if (rel > maxRel && Double.isFinite(rel)) {
            maxRel = rel;
            maxRelAt = path;
        }
        double tol = Math.max(REL * Math.max(scale, Math.abs(ev)), quantum(ev));
        if (!(Math.abs(ev - av) <= tol)) add(path, "py=" + ev + " java=" + av + " (|Δ|=" + Math.abs(ev - av) + " tol=" + tol + ")");
    }

    private void text(String e, String a, String path) {
        if (e.equals(a)) return;
        if (exact) {
            add(path, "문자열 py=" + e + " java=" + a);
            return;
        }
        Matcher me = NUM.matcher(e);
        Matcher ma = NUM.matcher(a);
        String se = me.replaceAll("#");
        String sa = ma.replaceAll("#");
        if (!se.equals(sa)) {
            add(path, "문자열\n      py:   " + abbreviateS(e) + "\n      java: " + abbreviateS(a));
            return;
        }
        me.reset();
        ma.reset();
        while (me.find() && ma.find()) {
            String te = me.group();
            String ta = ma.group();
            if (te.equals(ta)) continue;
            double ve = Double.parseDouble(te);
            double va = Double.parseDouble(ta);
            if (Math.abs(ve) < NOISE && Math.abs(va) < NOISE) continue;
            double q = printedQuantum(te);
            double tol = Math.max(1e-6 * Math.max(Math.abs(ve), Math.abs(va)), 1.01 * q);
            if (!(Math.abs(ve - va) <= tol)) {
                add(path, "문자열 숫자 " + te + " vs " + ta + "\n      py:   " + abbreviateS(e) + "\n      java: " + abbreviateS(a));
                return;
            }
        }
    }

    /** 출력된 숫자 문자열의 마지막 자리 크기. */
    static double printedQuantum(String t) {
        String m = t;
        int exp = 0;
        int ei = Math.max(t.indexOf('e'), t.indexOf('E'));
        if (ei >= 0) {
            exp = Integer.parseInt(t.substring(ei + 1));
            m = t.substring(0, ei);
        }
        int dot = m.indexOf('.');
        int dec = dot < 0 ? 0 : m.length() - dot - 1;
        return Math.pow(10, exp - dec);
    }

    /** CSV: 행 수·문자열 칸은 정확히, 숫자 칸은 열 단위 배열 허용오차로. */
    private void csv(String e, String a, String path) {
        List<String[]> er = parse(e);
        List<String[]> ar = parse(a);
        if (!e.startsWith("﻿") || !a.startsWith("﻿")) add(path, "BOM 없음");
        if (er.size() != ar.size()) {
            add(path, "행 수 py=" + er.size() + " java=" + ar.size());
            return;
        }
        if (er.isEmpty()) return;
        int cols = er.get(0).length;
        for (int c = 0; c < cols; c++) {
            double sc = 0;
            for (int r = 1; r < er.size(); r++) {
                try {
                    sc = Math.max(sc, Math.abs(Double.parseDouble(er.get(r)[c])));
                } catch (NumberFormatException | ArrayIndexOutOfBoundsException ignored) {
                    // 문자열 칸
                }
            }
            for (int r = 0; r < er.size(); r++) {
                String[] ex = er.get(r);
                String[] ac = ar.get(r);
                if (ex.length != ac.length) {
                    add(path + "#" + r, "칸 수 py=" + ex.length + " java=" + ac.length);
                    return;
                }
                if (ex[c].equals(ac[c])) continue;
                try {
                    double ve = Double.parseDouble(ex[c]);
                    double va = Double.parseDouble(ac[c]);
                    double tol = Math.max(REL * sc, Math.max(quantum(ve), 1.01 * printedQuantum(ex[c])));
                    if (!(Math.abs(ve - va) <= tol)) add(path + "#" + r + "," + c, "py=" + ex[c] + " java=" + ac[c] + " tol=" + tol);
                } catch (NumberFormatException nfe) {
                    add(path + "#" + r + "," + c, "py=" + ex[c] + " java=" + ac[c]);
                }
            }
        }
        // 줄바꿈: Excel 방언 \r\n
        if (e.contains("\r\n") != a.contains("\r\n")) add(path, "줄바꿈 형식 불일치");
    }

    static List<String[]> parse(String text) {
        List<String[]> out = new ArrayList<>();
        try (java.io.BufferedReader br = new java.io.BufferedReader(new StringReader(text.replace("﻿", "")))) {
            for (String line; (line = br.readLine()) != null; ) if (!line.isEmpty()) out.add(line.split(",", -1));
        } catch (IOException ex) {
            throw new IllegalStateException(ex);
        }
        return out;
    }

    static String abbreviate(JsonNode n) {
        return abbreviateS(n.toString());
    }

    static String abbreviateS(String s) {
        return s.length() > 300 ? s.substring(0, 300) + "…" : s;
    }
}
