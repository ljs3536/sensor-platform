package com.sensorplatform.device.dto;

import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** SRSS 평가 구간 저장 요청 */
@Getter
@Setter
@NoArgsConstructor
public class SrssLimitRequest {

    /** 위험 기준(mm/s, 필수) */
    private Double limitMmS;

    /** 양호 상한(주의 상한과 함께) */
    private Double goodMmS;

    /** 주의 상한 */
    private Double cautionMmS;
}
