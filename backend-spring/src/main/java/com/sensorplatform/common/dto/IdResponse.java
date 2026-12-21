package com.sensorplatform.common.dto;

import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 처리 결과와 대상 ID 응답({@code {"ok": true, "id": 1}}). */
@Getter
@Setter
@NoArgsConstructor
public class IdResponse {

    /** 처리 성공 여부 */
    private Boolean ok = Boolean.TRUE;

    /** 대상 ID */
    private Long id;

    public IdResponse(long id) {
        this.id = id;
    }
}
