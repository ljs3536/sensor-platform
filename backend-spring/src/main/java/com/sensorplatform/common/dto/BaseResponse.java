package com.sensorplatform.common.dto;

import com.fasterxml.jackson.annotation.JsonAnyGetter;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 공통 응답의 부모. 값 몇 개를 덧붙이려고 전용 DTO를 만들지 않도록, {@code with(키, 값)}으로 넣은 값을
 * JSON 최상위 키로 내보낸다. 화면이 구조로 읽는 복합 응답은 전용 DTO를 쓴다.
 */
public abstract class BaseResponse {

    private final Map<String, Object> extra = new LinkedHashMap<>();

    protected void putExtra(String key, Object value) {
        extra.put(key, value);
    }

    /** 덧붙인 값(JSON 최상위 키로 나간다) */
    @JsonAnyGetter
    public Map<String, Object> extraFields() {
        return extra;
    }
}
