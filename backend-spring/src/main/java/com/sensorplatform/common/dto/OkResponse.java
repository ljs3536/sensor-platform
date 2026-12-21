package com.sensorplatform.common.dto;

import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/**
 * 처리 결과 공통 응답({@code {"ok": true, ...}}).
 * 단순 변경 API는 전용 DTO 대신 {@code OkResponse.success().with("mac", mac)}처럼 값을 덧붙인다.
 */
@Getter
@Setter
@NoArgsConstructor
public class OkResponse extends BaseResponse {

    /** 처리 성공 여부 */
    private Boolean ok = Boolean.TRUE;

    /** 성공 응답 */
    public static OkResponse success() {
        return new OkResponse();
    }

    /** 응답에 값을 덧붙인다(null도 그대로 나간다). */
    public OkResponse with(String key, Object value) {
        putExtra(key, value);
        return this;
    }
}
