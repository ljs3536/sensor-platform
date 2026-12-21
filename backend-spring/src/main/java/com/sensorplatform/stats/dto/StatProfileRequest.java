package com.sensorplatform.stats.dto;

import java.util.Map;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 진동 통계 기준 등록 요청 */
@Getter
@Setter
@NoArgsConstructor
public class StatProfileRequest {

    /** 계산 설정(통계 엔진이 검증) */
    private Object settings = Map.of();

    /** 메모(200자 이하) */
    private String note;
}
