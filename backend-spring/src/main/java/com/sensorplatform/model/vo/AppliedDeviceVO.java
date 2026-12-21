package com.sensorplatform.model.vo;

import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 모델이 적용된 장치 */
@Getter
@Setter
@NoArgsConstructor
public class AppliedDeviceVO {

    /** MAC */
    private String mac;

    /** 표시 이름 */
    private String displayName;

    /** 자동 추론 여부(1/0, SQL COALESCE 결과라 숫자) */
    private Integer autoInferEnabled;

    /** 진동 모델 지정의 센서 종류(초음파는 NULL) */
    private String sensorType;
}
