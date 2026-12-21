package com.sensorplatform.user.dto;

import java.util.List;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 그룹 배정 장치 교체 요청 */
@Getter
@Setter
@NoArgsConstructor
public class GroupDevicesRequest {

    /** 배정할 MAC 목록 */
    private List<String> macs;
}
