package com.sensorplatform.stats.vo;

import java.util.Date;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 통계 대시보드 대상 장치 */
@Getter
@Setter
@NoArgsConstructor
public class StatDeviceVO {

    /** 센서 MAC */
    private String mac;

    /** 표시 이름 */
    private String displayName;

    /** 설치 위치 */
    private String location;

    /** 마지막 수신 센서 종류 */
    private String lastSensor;

    /** 센서 종류별 표시 설정(JSON 문자열) */
    private String kindView;

    /** 마지막 수신 시각 */
    private Date lastAt;
}
