package com.sensorplatform.model.vo;

import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 학습·추론 대상 표본 조회 조건(초음파 패킷 · PIEZO 패킷 · ADXL 세트 공용) */
@Getter
@Setter
@NoArgsConstructor
public class SampleSearchVO {

    /** MAC */
    private String mac;

    /** 진동 센서 종류(PIEZO/ADXL, 진동 전용) */
    private String sensorType;

    /** 시작 시각 */
    private String startAt;

    /** 끝 시각 */
    private String endAt;

    /** Y=분석됨, N=미분석, NULL=전체 */
    private String analyzed;

    /** 이상 여부 필터 */
    private Boolean anomaly;

    /** 최소 점수 */
    private Double scoreMin;

    /** 최대 점수 */
    private Double scoreMax;

    /** 이 모델의 학습 패킷만 */
    private Long trainOf;

    /** 통계 제외 패킷 숨김 */
    private Boolean hideExcluded;

    /** 이 모델의 수동 추론 결과도 조인(0 = 안 함) */
    private Long manualModel;

    /** 최대 건수 */
    private Integer limit;

    /** 시작 위치 */
    private Long offset;
}
