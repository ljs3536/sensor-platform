package com.sensorplatform.model.vo;

import java.util.Date;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 모델의 자동 추론 누적 통계 */
@Getter
@Setter
@NoArgsConstructor
public class ModelInferStatsVO {

    /** 총 건수 */
    private Long total;

    /** 이상 건수 */
    private Long anomalies;

    /** 최소 점수 */
    private Double scoreMin;

    /** 최대 점수 */
    private Double scoreMax;

    /** 평균 점수 */
    private Double scoreMean;

    /** 최근 추론 시각 */
    private Date lastAt;
}
