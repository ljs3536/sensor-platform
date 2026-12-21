package com.sensorplatform.model.vo;

import com.fasterxml.jackson.annotation.JsonIgnore;
import java.util.Date;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 추론 이력 행 */
@Getter
@Setter
@NoArgsConstructor
public class InferHistoryVO {

    /** 추론 ID */
    private Long id;

    /** 패킷 ID(보관 삭제 시 NULL) */
    private Long packetId;

    /** 모델 ID(삭제 시 NULL) */
    private Long modelId;

    /** 모델 이름 */
    private String modelName;

    /** 모델 삭제 여부(1/0) */
    private Integer modelDeleted;

    /** MAC */
    private String mac;

    /** 장치 표시 이름 */
    private String displayName;

    /** auto/manual */
    private String source;

    /** 점수 */
    private Double score;

    /** 임계값 */
    private Double threshold;

    /** 이상 여부 */
    private Boolean anomaly;

    /** 도메인 */
    private String sensorDomain;

    /** ADXL 세트 키 */
    private String setKey;

    /** 채널별 설명 JSON 원문(DB) */
    @JsonIgnore
    private String detailRaw;

    /** 채널별 설명 */
    private Object detailJson;

    /** 요청 사용자 ID */
    private Long createdBy;

    /** 요청 사용자 이름 */
    private String createdByName;

    /** 추론 시각 */
    private Date createdAt;

    /** 패킷 수신 시각 */
    private Date packetReceivedAt;
}
