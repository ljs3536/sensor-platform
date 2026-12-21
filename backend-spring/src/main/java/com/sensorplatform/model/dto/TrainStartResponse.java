package com.sensorplatform.model.dto;

import com.sensorplatform.common.dto.OkResponse;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 학습 접수 결과(진동은 제외 표본 수·전처리 격자를 덧붙인다) */
@Getter
@Setter
@NoArgsConstructor
public class TrainStartResponse extends OkResponse {

    /** 접수 여부 */
    private Boolean accepted = Boolean.TRUE;

    /** 모델 ID */
    private Long modelId;

    /** 상태 */
    private String status = "training";

    /** 학습에 쓴 표본 수 */
    private Integer packetCount;

    /** 모델 구조 */
    private String arch;
}
