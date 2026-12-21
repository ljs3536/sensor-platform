package com.sensorplatform.model.dto;

import com.sensorplatform.common.dto.OkResponse;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 수동 추론 결과(진동은 setKey·srssMms·idle을 덧붙인다) */
@Getter
@Setter
@NoArgsConstructor
public class InferResponse extends OkResponse {

    /** 추론 ID */
    private Long inferId;

    /** 모델 ID */
    private Long modelId;

    /** 모델 이름 */
    private String modelName;

    /** 대표 패킷 ID */
    private Long packetId;

    /** MAC */
    private String mac;

    /** 점수 */
    private Double score;

    /** 임계값 */
    private Double threshold;

    /** 이상 여부 */
    private Boolean anomaly;

    /** 채널별 설명 */
    private Object detail;
}
