package com.sensorplatform.stats.vo;

import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 장치별 진동 임계값({@code srss_limit}, mm/s) */
@Getter
@Setter
@NoArgsConstructor
public class SrssLimitVO {

    /** 센서 MAC */
    private String mac;

    /** 위험 상한 */
    private Double limitMmS;

    /** 양호 상한 */
    private Double goodMmS;

    /** 주의 상한 */
    private Double cautionMmS;
}
