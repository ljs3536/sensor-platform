package com.sensorplatform.monitor.dto;

import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 실시간 그래프 보기 옵션(조회·저장 공용) */
@Getter
@Setter
@NoArgsConstructor
public class MonitorViewSetting {

    /** 보기 옵션(진동 그래프 엔진이 해석하는 유동 구조) */
    private Object options;
}
