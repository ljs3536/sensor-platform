package com.sensorplatform.model.dto;

import com.sensorplatform.common.dto.BaseResponse;
import java.util.Date;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 학습 상태(학습 중이면 AI 서버 실행 여부를 덧붙인다) */
@Getter
@Setter
@NoArgsConstructor
public class TrainStatusResponse extends BaseResponse {

    /** 모델 ID */
    private Long id;

    /** 이름 */
    private String name;

    /** MAC */
    private String mac;

    /** 상태 */
    private String status;

    /** 오류 */
    private String error;

    /** 표본 수 */
    private Integer sampleCount;

    /** 임계값 */
    private Double threshold;

    /** 최소 점수 */
    private Double scoreMin;

    /** 최대 점수 */
    private Double scoreMax;

    /** 평균 점수 */
    private Double scoreMean;

    /** 소요 시간(초) */
    private Double trainSeconds;

    /** 예상 시간(초) */
    private Double trainEstimate;

    /** 시작 시각 */
    private Date createdAt;

    /** 종료 시각 */
    private Date trainedAt;

    /** 응답에 값을 덧붙인다(null도 그대로 나간다). */
    public TrainStatusResponse with(String key, Object value) {
        putExtra(key, value);
        return this;
    }
}
