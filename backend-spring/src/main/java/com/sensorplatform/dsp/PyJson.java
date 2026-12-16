package com.sensorplatform.dsp;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * Python {@code json.dumps}와 같은 모양의 JSON 직렬화.
 * <p>
 * 통계 설정 해시({@code sort_keys}, 간결 구분자)·히스토그램 문자열·내보내기 설정 파일(indent=2)이
 * 기존 compute 결과와 같은 바이트가 되도록 실수는 Python {@code repr} 규칙으로 쓴다.
 */
public final class PyJson {

    private PyJson() {}

    /** 간결 형식 {@code separators=(",", ":")}. */
    public static String compact(Object value, boolean sortKeys) {
        StringBuilder sb = new StringBuilder();
        write(sb, value, sortKeys, -1, 0, ",", ":");
        return sb.toString();
    }

    /** {@code indent=2, ensure_ascii=False} 형식. */
    public static String pretty(Object value) {
        StringBuilder sb = new StringBuilder();
        write(sb, value, false, 2, 0, ",", ": ");
        return sb.toString();
    }

    private static void write(StringBuilder sb, Object v, boolean sort, int indent, int level, String itemSep, String keySep) {
        if (v == null) {
            sb.append("null");
        } else if (v instanceof Boolean b) {
            sb.append(b ? "true" : "false");
        } else if (v instanceof Double || v instanceof Float) {
            double d = ((Number) v).doubleValue();
            if (Double.isNaN(d)) sb.append("NaN");
            else if (Double.isInfinite(d)) sb.append(d > 0 ? "Infinity" : "-Infinity");
            else sb.append(Py.repr(d));
        } else if (v instanceof Number n) {
            sb.append(n instanceof java.math.BigDecimal bd ? bd.toPlainString() : n.toString());
        } else if (v instanceof CharSequence cs) {
            quote(sb, cs.toString());
        } else if (v instanceof Map<?, ?> m) {
            List<Map.Entry<?, ?>> entries = new ArrayList<>(m.entrySet());
            if (sort) entries.sort((a, b) -> String.valueOf(a.getKey()).compareTo(String.valueOf(b.getKey())));
            if (entries.isEmpty()) {
                sb.append("{}");
                return;
            }
            sb.append('{');
            boolean first = true;
            for (Map.Entry<?, ?> e : entries) {
                if (!first) sb.append(itemSep);
                newline(sb, indent, level + 1);
                quote(sb, String.valueOf(e.getKey()));
                sb.append(keySep);
                write(sb, e.getValue(), sort, indent, level + 1, itemSep, keySep);
                first = false;
            }
            newline(sb, indent, level);
            sb.append('}');
        } else if (v instanceof Collection<?> c) {
            writeList(sb, new ArrayList<>(c), sort, indent, level, itemSep, keySep);
        } else if (v instanceof double[] arr) {
            List<Object> l = new ArrayList<>();
            for (double d : arr) l.add(d);
            writeList(sb, l, sort, indent, level, itemSep, keySep);
        } else {
            quote(sb, v.toString());
        }
    }

    private static void writeList(StringBuilder sb, List<?> c, boolean sort, int indent, int level, String itemSep, String keySep) {
        if (c.isEmpty()) {
            sb.append("[]");
            return;
        }
        sb.append('[');
        boolean first = true;
        for (Object o : c) {
            if (!first) sb.append(itemSep);
            newline(sb, indent, level + 1);
            write(sb, o, sort, indent, level + 1, itemSep, keySep);
            first = false;
        }
        newline(sb, indent, level);
        sb.append(']');
    }

    private static void newline(StringBuilder sb, int indent, int level) {
        if (indent < 0) return;
        sb.append('\n');
        sb.append(" ".repeat(indent * level));
    }

    private static void quote(StringBuilder sb, String s) {
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                default -> {
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
                }
            }
        }
        sb.append('"');
    }
}
