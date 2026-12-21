package com.sensorplatform.system.dto;

import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 원본 데이터 보관 기간 설정(조회·저장 공용) */
@Getter
@Setter
@NoArgsConstructor
public class RetentionSetting {

    /** 보관 일수(0 = 영구 보관, 기본 180). 요청은 숫자·숫자 문자열 허용 */
    private Object days;
}
