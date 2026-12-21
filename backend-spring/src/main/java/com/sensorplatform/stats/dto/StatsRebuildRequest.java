package com.sensorplatform.stats.dto;

import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 통계 재집계 요청 */
@Getter
@Setter
@NoArgsConstructor
public class StatsRebuildRequest {

    /** 대상(vibration/ultrasonic/all) */
    private String target = "all";
}
