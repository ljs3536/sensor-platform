package com.sensorplatform.system.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 헬스체크 응답 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@Getter
@Setter
@NoArgsConstructor
public class HealthResponse {

    /** 정상 여부 */
    private Boolean ok;

    /** DB 연결 여부(ready만) */
    @JsonProperty("db_ok")
    private Boolean dbOk;

    /** 오류 메시지(장애 시) */
    private String error;
}
