package com.sensorplatform.system.service.impl;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sensorplatform.system.mapper.SystemMapper;
import com.sensorplatform.system.service.SettingStore;
import java.util.Map;
import org.springframework.stereotype.Service;

/** {@link SettingStore} 구현. */
@Service("settingStore")
public class SettingStoreImpl implements SettingStore {

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private final SystemMapper systemMapper;
    private final ObjectMapper mapper;

    /**
     * 설정 저장소 서비스를 초기화한다.
     *
     * @param systemMapper {@code app_setting} 조회·UPSERT 매퍼
     * @param mapper       Jackson JSON 매퍼
     */
    public SettingStoreImpl(SystemMapper systemMapper, ObjectMapper mapper) {
        this.systemMapper = systemMapper;
        this.mapper = mapper;
    }

    /** 저장된 JSON 객체. 없거나 객체가 아니면 null. */
    @Override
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

    /** 지정된 키의 설정 값을 JSON으로 직렬화해 {@code app_setting}에 UPSERT한다. */
    @Override
    public void put(String key, Object value) {
        systemMapper.upsertSetting(key, toJson(value));
    }

    /** 임의의 객체를 JSON 문자열로 직렬화한다({@code null}이면 빈 객체 {@code "{}"}). */
    @Override
    public String toJson(Object value) {
        try {
            return mapper.writeValueAsString(value == null ? Map.of() : value);
        } catch (Exception ex) {
            throw new IllegalArgumentException("JSON 직렬화 실패: " + ex.getMessage(), ex);
        }
    }

    /** DB JSON 컬럼(문자열) → 객체. 실패 시 원문 유지. */
    @Override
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

    /** 결과 맵에서 지정한 여러 JSON 문자열 필드를 제자리에서 역직렬화한다. */
    @Override
    public void parseJsonFields(Map<String, Object> row, String... keys) {
        for (String k : keys) {
            if (row.containsKey(k)) row.put(k, parseJson(row.get(k)));
        }
    }

    /** 내부에서 사용하는 Jackson {@link ObjectMapper} 인스턴스를 반환한다. */
    @Override
    public ObjectMapper mapper() {
        return mapper;
    }
}
