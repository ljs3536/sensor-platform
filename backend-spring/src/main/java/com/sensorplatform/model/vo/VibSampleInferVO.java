package com.sensorplatform.model.vo;

import com.fasterxml.jackson.annotation.JsonIgnore;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 진동 표본 1건의 추론 이력 */
@Getter
@Setter
@NoArgsConstructor
public class VibSampleInferVO extends PacketInferVO {

    /** 채널별 설명 JSON 원문(DB) */
    @JsonIgnore
    private String detailRaw;

    /** 채널별 설명 */
    private Object detailJson;
}
