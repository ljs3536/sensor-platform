package com.sensorplatform.user.dto;

import java.util.List;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 그룹 배정 장치 조회 결과 */
@Getter
@Setter
@NoArgsConstructor
public class GroupDevicesResponse {

    /** 그룹 ID */
    private Long groupId;

    /** 그룹에 배정된 MAC */
    private List<String> assignedMacs;

    /** 어느 그룹에도 없는 MAC */
    private List<String> unassignedMacs;
}
