package com.sensorplatform.common.dto;

import com.fasterxml.jackson.annotation.JsonIgnore;
import java.util.HashSet;
import java.util.Set;

/**
 * 부분 수정(PATCH) 요청 기반 클래스.
 * <p>
 * JSON 본문에 실제로 들어온 필드만 바꿔야 하므로(값이 {@code null}이어도 "보냄"과 "안 보냄"을 구분),
 * 하위 클래스의 setter가 {@link #mark(String)}로 받은 필드 이름을 기록하고 서비스는 {@link #has(String)}로 확인한다.
 */
public abstract class PatchRequest {

    @JsonIgnore
    private final Set<String> present = new HashSet<>();

    /** setter에서 호출: 이 필드가 본문에 있었음을 기록한다. */
    protected void mark(String field) {
        present.add(field);
    }

    /** 본문에 이 필드가 있었는지 */
    public boolean has(String field) {
        return present.contains(field);
    }
}
