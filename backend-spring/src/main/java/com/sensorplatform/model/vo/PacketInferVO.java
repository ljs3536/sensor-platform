package com.sensorplatform.model.vo;

import java.util.Date;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 패킷 1건의 추론 이력 */
@Getter
@Setter
@NoArgsConstructor
public class PacketInferVO {

    /** 추론 ID */
    private Long id;

    /** auto/manual */
    private String source;

    /** 점수 */
    private Double score;

    /** 임계값 */
    private Double threshold;

    /** 이상 여부 */
    private Boolean anomaly;

    /** 추론 시각 */
    private Date createdAt;

    /** 모델 ID */
    private Long modelId;

    /** 모델 이름 */
    private String modelName;
}
