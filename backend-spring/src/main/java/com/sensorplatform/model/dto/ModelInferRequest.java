package com.sensorplatform.model.dto;

import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 수동 추론 요청(초음파·PIEZO는 packetId, ADXL은 mac+setKey) */
@Getter
@Setter
@NoArgsConstructor
public class ModelInferRequest {

    /** 모델 ID */
    private Object modelId;

    /** 패킷 ID */
    private Object packetId;

    /** MAC(ADXL) */
    private String mac;

    /** 세트 키(ADXL) */
    private String setKey;
}
