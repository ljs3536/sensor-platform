package com.sensorplatform.device.dto;

import com.fasterxml.jackson.annotation.JsonAlias;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 장치 모델 지정 요청(초음파 active-model · 진동 vib-model 공용) */
@Getter
@Setter
@NoArgsConstructor
public class ModelAssignRequest {

    /** 진동 센서 종류(PIEZO/ADXL, 진동 전용) */
    private String sensorType;

    /** 모델 ID(NULL = 초음파 기본 모델 / 진동 지정 해제) */
    @JsonAlias("activeModelId")
    private Long modelId;

    /** 자동 추론 여부(생략 = true) */
    private Boolean autoInferEnabled;
}
