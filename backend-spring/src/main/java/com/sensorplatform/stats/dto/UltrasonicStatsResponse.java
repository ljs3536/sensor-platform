package com.sensorplatform.stats.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;
import java.util.Map;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 초음파 통계 대시보드. 장치 항목은 계산 결과 유동 구조라 Map으로 둔다. */
@Getter
@Setter
@NoArgsConstructor
public class UltrasonicStatsResponse {

    /** 조회 기간 */
    private String period;

    /** 시계열 단위(hour/day) */
    private String bucket;

    /** 조회 시작 시각 */
    private String start;

    /** 최종 집계 시각 */
    @JsonProperty("updated_at")
    private String updatedAt;

    /** 기준 기간(일) */
    @JsonProperty("baseline_days")
    private Object baselineDays;

    /** 주파수 대역 정의 */
    private List<Map<String, Object>> bands;

    /** 센서·패킷 합계 */
    private Map<String, Object> totals;

    /** 장치별 기준·최신값·요약·시계열 */
    private List<Map<String, Object>> sensors;
}
