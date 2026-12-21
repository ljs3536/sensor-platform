package com.sensorplatform.device.vo;

import java.util.Set;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 장치 목록 조회 조건 */
@Getter
@Setter
@NoArgsConstructor
public class DeviceSearchVO {

    /** 표시 이름 있는 장치만 */
    private Boolean named;

    /** 마지막 센서 종류 */
    private String sensorType;

    /** 그룹 미배정 장치만(관리자) */
    private Boolean unassigned;

    /** 관리자 여부(전체 MAC) */
    private Boolean isAdmin;

    /** 비관리자 허용 MAC */
    private Set<String> macs;
}
