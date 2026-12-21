package com.sensorplatform.stats.dto;

import com.sensorplatform.common.dto.PatchRequest;
import lombok.Getter;
import lombok.Setter;

/** 초음파 기준 기간 변경 요청({@code days} 또는 {@code mac}+{@code action}) */
@Getter
@Setter
public class StatBaselineRequest extends PatchRequest {

    /** 기준 기간(일, 1~90, 관리자 전용) */
    private Object days;

    /** 기준 시작점을 바꿀 센서 MAC */
    private String mac;

    /** reset = 지금부터 다시 모음, auto = 첫 집계 시각부터 */
    private String action;

    public void setDays(Object days) {
        this.days = days;
        mark("days");
    }
}
