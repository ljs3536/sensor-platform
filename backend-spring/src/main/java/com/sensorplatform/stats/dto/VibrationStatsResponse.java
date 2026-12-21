package com.sensorplatform.stats.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;
import java.util.Map;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 진동 통계 대시보드. 장치 항목은 집계 열 이름 그대로인 유동 구조라 Map으로 둔다. */
@Getter
@Setter
@NoArgsConstructor
public class VibrationStatsResponse {

    /** 최종 집계 시각 */
    @JsonProperty("updated_at")
    private String updatedAt;

    /** 조회 기간 */
    private String period;

    /** 조회 시작 시각 */
    private String since;

    /** 시계열 단위(hour/day) */
    private String bucket;

    /** 장치·센서 종류별 요약과 시계열 */
    private List<Map<String, Object>> items;

    /** 적용된 통계 기준 */
    private Map<String, Object> profile;
}
