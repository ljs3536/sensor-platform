package com.sensorplatform.analysis.vo;

import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 패킷 최소 식별 정보(ID·MAC·센서 종류): packetIds 요청의 존재·권한·종류 검증용 */
@Getter
@Setter
@NoArgsConstructor
public class PacketRefVO {

    /** 패킷 ID */
    private Long id;

    /** 소속 장치 MAC */
    private String mac;

    /** 센서 종류(PIEZO/ADXL/ULTRASONIC) */
    private String sensorType;
}
