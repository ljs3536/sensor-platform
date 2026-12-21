package com.sensorplatform.model.dto;

import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 수동 추론 이력 삭제 요청({ids} 또는 {mac, modelId?, all:true}) */
@Getter
@Setter
@NoArgsConstructor
public class InferHistoryDeleteRequest {

    /** 추론 ID 목록 */
    private Object ids;

    /** 조건 전체 삭제 여부 */
    private Object all;

    /** MAC */
    private String mac;

    /** 모델 ID */
    private Object modelId;
}
