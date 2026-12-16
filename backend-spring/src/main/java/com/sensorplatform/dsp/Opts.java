package com.sensorplatform.dsp;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 분석 옵션(JSON 맵) 접근 도우미. Python {@code dict.get(...) or {}} 의미. */
public final class Opts {

    private Opts() {}

    /** {@code x or {}}: 맵이면 그대로, 아니면 빈 맵. */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> map(Object v) {
        return v instanceof Map<?, ?> m ? (Map<String, Object>) m : new LinkedHashMap<>();
    }

    /** {@code options["piezo"]} 같은 필수 블록 (맵이 아니면 계산 불가 오류). */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> block(Map<String, Object> options, String key) {
        Object v = options.get(key);
        if (v instanceof Map<?, ?> m) return (Map<String, Object>) m;
        throw new DspError("옵션 '" + key + "' 형식 오류");
    }

    /** 중첩 맵 재귀 병합 깊은 사본 ({@code _merge}). */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> merge(Map<String, Object> base, Object raw) {
        Map<String, Object> out = deepCopy(base);
        if (!(raw instanceof Map<?, ?> r)) return out;
        for (Map.Entry<?, ?> e : r.entrySet()) {
            String k = String.valueOf(e.getKey());
            Object v = e.getValue();
            if (v instanceof Map<?, ?> vm && out.get(k) instanceof Map<?, ?> om) {
                out.put(k, merge((Map<String, Object>) om, vm));
            } else {
                out.put(k, deepCopy(v));
            }
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    public static <T> T deepCopy(T v) {
        if (v instanceof Map<?, ?> m) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : m.entrySet()) out.put(String.valueOf(e.getKey()), deepCopy(e.getValue()));
            return (T) out;
        }
        if (v instanceof List<?> l) {
            List<Object> out = new ArrayList<>(l.size());
            for (Object o : l) out.add(deepCopy(o));
            return (T) out;
        }
        return v;
    }

    /** 순서 있는 맵 생성 (키, 값, 키, 값 ...). */
    public static Map<String, Object> of(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }
}
