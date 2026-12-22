package com.sensorplatform.user.service.impl;

import com.sensorplatform.common.error.ApiException;
import com.sensorplatform.common.support.Values;
import com.sensorplatform.device.mapper.DeviceMapper;
import com.sensorplatform.user.dto.GroupDevicesResponse;
import com.sensorplatform.user.dto.GroupSaveRequest;
import com.sensorplatform.user.event.AccessChangedEvent;
import com.sensorplatform.user.mapper.UserGroupMapper;
import com.sensorplatform.user.service.GroupAdminService;
import com.sensorplatform.user.vo.SensorGroupVO;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** {@link GroupAdminService} 구현. */
@Service("groupAdminService")
public class GroupAdminServiceImpl implements GroupAdminService {

    private final UserGroupMapper userGroupMapper;
    private final DeviceMapper deviceMapper;
    private final ApplicationEventPublisher events;

    public GroupAdminServiceImpl(UserGroupMapper userGroupMapper, DeviceMapper deviceMapper,
                                 ApplicationEventPublisher events) {
        this.userGroupMapper = userGroupMapper;
        this.deviceMapper = deviceMapper;
        this.events = events;
    }

    @Override
    public List<SensorGroupVO> listGroups() {
        return userGroupMapper.selectAllGroups();
    }

    @Override
    public SensorGroupVO createGroup(GroupSaveRequest req) {
        String name = Values.str(req.getName());
        String desc = Values.str(req.getDescription());
        Long parentId = req.getParentId();
        if (name.isEmpty() || name.length() > 100) {
            throw ApiException.badRequest("그룹 이름은 1~100자여야 합니다.");
        }
        if (desc.length() > 300) {
            throw ApiException.badRequest("그룹 설명은 300자 이하여야 합니다.");
        }
        if (parentId != null && userGroupMapper.countGroupById(parentId) == 0) {
            throw ApiException.badRequest("상위 그룹을 찾을 수 없습니다.");
        }
        SensorGroupVO row = new SensorGroupVO();
        row.setParentId(parentId);
        row.setName(name);
        row.setDescription(desc);
        userGroupMapper.insertGroup(row);
        return row;
    }

    @Override
    public void updateGroup(long id, GroupSaveRequest req) {
        requireGroup(id);
        if (req.has("name")) {
            String name = Values.str(req.getName());
            if (name.isEmpty() || name.length() > 100) throw ApiException.badRequest("그룹 이름은 1~100자여야 합니다.");
            userGroupMapper.updateGroupName(id, name);
        }
        if (req.has("description")) {
            String d = Values.str(req.getDescription());
            if (d.length() > 300) throw ApiException.badRequest("그룹 설명은 300자 이하여야 합니다.");
            userGroupMapper.updateGroupDescription(id, d);
        }
        if (req.has("parentId")) {
            Long parentId = req.getParentId();
            if (parentId != null && parentId == id) {
                throw ApiException.badRequest("자기 자신을 상위 그룹으로 지정할 수 없습니다.");
            }
            if (parentId != null && createsCycle(id, parentId)) {
                throw ApiException.badRequest("순환 계층 구조는 허용되지 않습니다.");
            }
            userGroupMapper.updateGroupParent(id, parentId);
            events.publishEvent(AccessChangedEvent.all());
        }
    }

    @Override
    public void deleteGroup(long id) {
        if (userGroupMapper.deleteGroup(id) == 0) {
            throw ApiException.notFound("그룹을 찾을 수 없습니다.");
        }
        events.publishEvent(AccessChangedEvent.all());
    }

    @Override
    public GroupDevicesResponse groupDevices(long id) {
        requireGroup(id);
        GroupDevicesResponse out = new GroupDevicesResponse();
        out.setGroupId(id);
        out.setAssignedMacs(userGroupMapper.selectGroupAssignedMacs(id));
        out.setUnassignedMacs(userGroupMapper.selectUnassignedMacs());
        return out;
    }

    @Override
    @Transactional
    public List<String> replaceGroupDevices(long id, List<String> macs) {
        requireGroup(id);
        LinkedHashSet<String> clean = new LinkedHashSet<>(Values.macList(macs));
        userGroupMapper.deleteGroupDevices(id);
        for (String mac : clean) {
            deviceMapper.ensureDevice(mac);
            userGroupMapper.insertGroupDevice(id, mac);
        }
        events.publishEvent(AccessChangedEvent.all());
        return new ArrayList<>(clean);
    }

    private void requireGroup(long id) {
        if (userGroupMapper.countGroupById(id) == 0) {
            throw ApiException.notFound("그룹을 찾을 수 없습니다.");
        }
    }

    /** 새 상위 그룹부터 조상을 따라 올라가며 자기 자신이 나오면 순환이다. */
    private boolean createsCycle(long groupId, long newParentId) {
        Long cur = newParentId;
        int guard = 0;
        while (cur != null && guard++ < 100) {
            if (cur == groupId) return true;
            cur = userGroupMapper.findGroupParentId(cur);
        }
        return false;
    }
}
