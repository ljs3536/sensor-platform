package com.sensorplatform.model.vo;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.Map;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 진단모델 목록 행 */
@Getter
@Setter
@NoArgsConstructor
public class ModelListItemVO extends AiModelVO {

    /** 적용 장치 수 */
    private Long appliedCount;

    /** 전처리 요약(초음파 ProtoNet은 NULL) */
    private Map<String, Object> preprocess;

    /** 지정한 장치의 현재 적용 모델인지(mac 지정 조회에만 있음) */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Boolean isActive;
}
