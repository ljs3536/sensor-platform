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

    /** 상위 그룹 ID(최상위면 NULL) */
    private Long parentId;

    /**
     * 하위 그룹의 배정 후보: 상위 그룹에 직접 배정된 MAC(아직 다른 하위 그룹에 나눠 주지 않은 센서).
     * 최상위 그룹이면 NULL(전체 센서·미배정 센서에서 고른다). ADMIN이 아니면 볼 수 있는 센서만.
     */
    private List<String> candidateMacs;
}
