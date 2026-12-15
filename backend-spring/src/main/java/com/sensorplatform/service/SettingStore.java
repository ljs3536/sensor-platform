package com.sensorplatform.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sensorplatform.mapper.SystemMapper;
import java.util.Map;
import org.springframework.stereotype.Service;

/** app_setting(JSON) 읽기·쓰기 및 JSON 컬럼 파싱 공통 서비스. */
@Service
public class SettingStore {

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private final SystemMapper systemMapper;
    private final ObjectMapper mapper;

    public SettingStore(SystemMapper systemMapper, ObjectMapper mapper) {
        this.systemMapper = systemMapper;
        this.mapper = mapper;
    }

    /** 저장된 JSON 객체. 없거나 객체가 아니면 null. */
    public Map<String, Object> getMap(String key) {
        String raw = systemMapper.findSettingValue(key);
        if (raw == null || raw.isBlank()) return null;
        try {
            Object parsed = mapper.readValue(raw, Object.class);
            if (parsed instanceof Map<?, ?>) {
                return mapper.convertValue(parsed, MAP_TYPE);
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    public void put(String key, Object value) {
        systemMapper.upsertSetting(key, toJson(value));
    }

    public String toJson(Object value) {
        try {
            return mapper.writeValueAsString(value == null ? Map.of() : value);
        } catch (Exception ex) {
            throw new IllegalArgumentException("JSON 직렬화 실패: " + ex.getMessage(), ex);
        }
    }

    /** DB JSON 컬럼(문자열) → 객체. 실패 시 원문 유지. */
    public Object parseJson(Object raw) {
        if (raw instanceof String s && !s.isBlank()) {
            try {
                return mapper.readValue(s, Object.class);
            } catch (Exception ignored) {
                return s;
            }
        }
        return raw;
    }

    public void parseJsonFields(Map<String, Object> row, String... keys) {
        for (String k : keys) {
            if (row.containsKey(k)) row.put(k, parseJson(row.get(k)));
        }
    }

    public ObjectMapper mapper() {
        return mapper;
    }
}
