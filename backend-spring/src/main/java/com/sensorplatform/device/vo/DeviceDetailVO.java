package com.sensorplatform.device.vo;

import com.fasterxml.jackson.annotation.JsonIgnore;
import java.util.Date;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 장치 상세: 목록 항목 + 최근 센서 설정·누적 패킷 수 */
@Getter
@Setter
@NoArgsConstructor
public class DeviceDetailVO extends DeviceVO {

    /** 최근 센서 설정 JSON 원문(DB) */
    @JsonIgnore
    private String configPayloadJson;

    /** 최근 센서 설정(MQTT) */
    private Object configPayload;

    /** 센서 설정 갱신 시각 */
    private Date configUpdatedAt;

    /** 누적 패킷 수 */
    private Long packetCount;
}
