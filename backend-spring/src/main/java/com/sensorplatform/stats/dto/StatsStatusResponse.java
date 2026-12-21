package com.sensorplatform.stats.dto;

import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 통계 집계 상태 */
@Getter
@Setter
@NoArgsConstructor
public class StatsStatusResponse {

    /** 진동 통계 최종 집계 시각 */
    private String vibrationUpdatedAt;

    /** 초음파 통계 최종 집계 시각 */
    private String ultrasonicUpdatedAt;

    /** 사용 중인 진동 통계 기준 */
    private Long activeProfileId;

    /** 재집계 진행 중 여부 */
    private Boolean rebuilding;

    /** 재집계 대상 */
    private Object rebuildTarget;

    /** 계산 가능 여부 */
    private Boolean computeAvailable;

    /** 부분 재집계 대기 버킷 수 */
    private Object recomputePending;
}
