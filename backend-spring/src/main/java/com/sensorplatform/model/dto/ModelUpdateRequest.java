package com.sensorplatform.model.dto;

import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 모델 수정 요청(이름 변경 · 임계값 변경 API 공용) */
@Getter
@Setter
@NoArgsConstructor
public class ModelUpdateRequest {

    /** 새 이름 */
    private String name;

    /** 임계값(숫자 또는 숫자 문자열) */
    private Object threshold;
}
