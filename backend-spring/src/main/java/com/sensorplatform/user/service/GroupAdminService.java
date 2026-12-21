package com.sensorplatform.user.service;

import com.sensorplatform.user.dto.GroupDevicesResponse;
import com.sensorplatform.user.dto.GroupSaveRequest;
import com.sensorplatform.user.vo.SensorGroupVO;
import java.util.List;

/** 관리자용 계층형 센서 그룹 관리(그룹 CRUD, 그룹-장치 배정). */
public interface GroupAdminService {

    /** 전체 그룹(장치 수·사용자 수 포함) */
    List<SensorGroupVO> listGroups();

    /** 그룹을 등록한다(상위 그룹 지정 가능). 생성된 그룹(ID 포함)을 돌려준다. */
    SensorGroupVO createGroup(GroupSaveRequest req);

    /** 그룹의 이름·설명·상위 그룹을 수정한다(본문에 있는 항목만, 순환 계층 금지). */
    void updateGroup(long id, GroupSaveRequest req);

    /** 그룹을 삭제한다. */
    void deleteGroup(long id);

    /** 그룹에 배정된 MAC과 어느 그룹에도 없는 MAC */
    GroupDevicesResponse groupDevices(long id);

    /** 그룹 배정 MAC을 전체 교체한다(없는 장치는 등록). 정규화된 MAC 목록을 돌려준다. */
    List<String> replaceGroupDevices(long id, List<String> macs);
}
