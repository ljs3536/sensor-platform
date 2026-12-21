package com.sensorplatform.analysis.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.sensorplatform.common.dto.PatchRequest;

/**
 * MEMS 보정·g/LSB 스케일 저장 요청.
 * <p>
 * 스케일은 {@code gPerLsb} 또는 {@code g_per_lsb}로 받는다. {@code gPerLsb} 키가 있으면(값이 null이어도) 그쪽을 쓴다.
 */
public class MemsCorrectionRequest extends PatchRequest {

    /** 주파수·감도 보정 설정 */
    private Object correction;

    /** g/LSB 스케일(camelCase 키) */
    private Object gPerLsb;

    /** g/LSB 스케일(snake_case 키) */
    private Object gPerLsbSnake;

    public Object getCorrection() {
        return correction;
    }

    public void setCorrection(Object correction) {
        this.correction = correction;
    }

    @JsonProperty("gPerLsb")
    public Object getGPerLsb() {
        return gPerLsb;
    }

    @JsonProperty("gPerLsb")
    public void setGPerLsb(Object gPerLsb) {
        this.gPerLsb = gPerLsb;
        mark("gPerLsb");
    }

    @JsonProperty("g_per_lsb")
    public Object getGPerLsbSnake() {
        return gPerLsbSnake;
    }

    @JsonProperty("g_per_lsb")
    public void setGPerLsbSnake(Object gPerLsbSnake) {
        this.gPerLsbSnake = gPerLsbSnake;
    }

    /** 요청한 스케일 값({@code gPerLsb} 키 우선) */
    public Object scale() {
        return has("gPerLsb") ? gPerLsb : gPerLsbSnake;
    }
}
