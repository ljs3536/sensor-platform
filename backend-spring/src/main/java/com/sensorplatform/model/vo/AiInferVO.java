package com.sensorplatform.model.vo;

import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 추론 결과(ai_infer) 등록 행 */
@Getter
@Setter
@NoArgsConstructor
public class AiInferVO {

    /** 추론 ID(등록 후 채워짐) */
    private Long id;

    /** 대표 패킷 ID */
    private Long packetId;

    /** ADXL 세트 키 */
    private String setKey;

    /** 모델 ID */
    private Long modelId;

    /** 도메인(NULL = ultrasonic) */
    private String sensorDomain;

    /** 모델 이름 사본 */
    private String modelName;

    /** MAC */
    private String mac;

    /** auto/manual */
    private String source;

    /** 점수 */
    private Double score;

    /** 임계값 */
    private Double threshold;

    /** 이상 여부 */
    private Boolean anomaly;

    /** 채널별 설명 JSON */
    private String detailJson;

    /** 요청 사용자 ID */
    private Long createdBy;
}
