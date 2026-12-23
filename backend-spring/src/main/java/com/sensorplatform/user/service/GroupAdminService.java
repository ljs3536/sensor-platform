package com.sensorplatform.user.service;

import com.sensorplatform.common.security.AppUserPrincipal;
import com.sensorplatform.user.dto.GroupDevicesResponse;
import com.sensorplatform.user.dto.GroupSaveRequest;
import com.sensorplatform.user.vo.SensorGroupVO;
import java.util.List;

/**
 * 관리자용 계층형 센서 그룹 관리(그룹 CRUD, 그룹-장치 배정).
 *
 * ADMIN은 전체 그룹을 다룬다. 그 밖의 요청자는 {@link AdminScope} 범위(소속 그룹과 하위 그룹) 안에서만 다루며,
 * 소속 그룹 자체의 이름·위치 변경과 삭제, 최상위 그룹 생성은 할 수 없다.
 */
public interface GroupAdminService {

    /** 범위 안 그룹(장치 수·사용자 수 포함) */
    List<SensorGroupVO> listGroups(AppUserPrincipal actor);

    /** 그룹을 등록한다(상위 그룹 지정 가능). 생성된 그룹(ID 포함)을 돌려준다. */
    SensorGroupVO createGroup(AppUserPrincipal actor, GroupSaveRequest req);

    /** 그룹의 이름·설명·상위 그룹을 수정한다(본문에 있는 항목만, 순환 계층 금지). */
    void updateGroup(AppUserPrincipal actor, long id, GroupSaveRequest req);

    /** 그룹을 삭제한다. */
    void deleteGroup(AppUserPrincipal actor, long id);

    /** 그룹에 배정된 MAC과 어느 그룹에도 없는 MAC */
    GroupDevicesResponse groupDevices(AppUserPrincipal actor, long id);

    /**
     * 그룹 배정 MAC을 전체 교체한다(없는 장치는 등록). 정규화된 MAC 목록을 돌려준다.
     * 관리자가 아닌 요청자는 자기가 볼 수 있는 센서와 어느 그룹에도 없는 센서만 새로 넣을 수 있다.
     */
    List<String> replaceGroupDevices(AppUserPrincipal actor, long id, List<String> macs);

    /**
     * 장치 관리의 센서 등록·수정 전에 MAC 범위를 확인하고, 필요하면 그룹에 넣는다.
     * - ADMIN: 언제나 가능. {@code groupId}가 있으면 그 그룹에 넣는다.
     * - 그 밖: 이미 볼 수 있는 센서면 그대로 진행. 어느 그룹에도 없는 센서면 범위 안 {@code groupId}가 있어야 하고
     *   그 그룹에 넣는다. 다른 그룹에 배정된 센서는 거절한다.
     */
    void claimDevice(AppUserPrincipal actor, String mac, Long groupId);
}
