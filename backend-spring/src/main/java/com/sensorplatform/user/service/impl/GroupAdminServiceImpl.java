package com.sensorplatform.user.service.impl;

import com.sensorplatform.common.error.ApiException;
import com.sensorplatform.common.security.AppUserPrincipal;
import com.sensorplatform.common.support.Values;
import com.sensorplatform.device.mapper.DeviceMapper;
import com.sensorplatform.user.dto.GroupDevicesResponse;
import com.sensorplatform.user.dto.GroupSaveRequest;
import com.sensorplatform.user.event.AccessChangedEvent;
import com.sensorplatform.user.mapper.UserGroupMapper;
import com.sensorplatform.user.service.AccessControlService;
import com.sensorplatform.user.service.AdminScope;
import com.sensorplatform.user.service.GroupAdminService;
import com.sensorplatform.user.vo.SensorGroupVO;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** {@link GroupAdminService} 구현. */
@Service("groupAdminService")
public class GroupAdminServiceImpl implements GroupAdminService {

    private final UserGroupMapper userGroupMapper;
    private final DeviceMapper deviceMapper;
    private final AccessControlService access;
    private final ApplicationEventPublisher events;

    public GroupAdminServiceImpl(UserGroupMapper userGroupMapper, DeviceMapper deviceMapper,
                                 AccessControlService access, ApplicationEventPublisher events) {
        this.userGroupMapper = userGroupMapper;
        this.deviceMapper = deviceMapper;
        this.access = access;
        this.events = events;
    }

    @Override
    public List<SensorGroupVO> listGroups(AppUserPrincipal actor) {
        List<SensorGroupVO> all = userGroupMapper.selectAllGroups();
        AdminScope scope = access.adminScope(actor);
        if (!scope.all()) {
            all.removeIf(g -> !scope.contains(g.getId()));
        }
        return all;
    }

    @Override
    public SensorGroupVO createGroup(AppUserPrincipal actor, GroupSaveRequest req) {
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
        if (!access.adminScope(actor).contains(parentId)) {
            throw ApiException.forbidden("FORBIDDEN_SCOPE", "자신의 소속 그룹(하위 그룹 포함) 아래에만 그룹을 만들 수 있습니다.");
        }
        SensorGroupVO row = new SensorGroupVO();
        row.setParentId(parentId);
        row.setName(name);
        row.setDescription(desc);
        userGroupMapper.insertGroup(row);
        return row;
    }

    @Override
    public void updateGroup(AppUserPrincipal actor, long id, GroupSaveRequest req) {
        requireGroup(id);
        AdminScope scope = access.adminScope(actor);
        requireStructureEditable(scope, id);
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
            if (!scope.contains(parentId)) {
                throw ApiException.forbidden("FORBIDDEN_SCOPE", "상위 그룹은 자신의 소속 그룹(하위 그룹 포함) 중에서 골라야 합니다.");
            }
            userGroupMapper.updateGroupParent(id, parentId);
            events.publishEvent(AccessChangedEvent.all());
        }
    }

    @Override
    public void deleteGroup(AppUserPrincipal actor, long id) {
        AdminScope scope = access.adminScope(actor);
        if (!scope.all()) {
            requireGroup(id);
            requireStructureEditable(scope, id);
            // 하위 그룹은 지우면 최상위로 올라가 범위 밖이 되므로, 먼저 옮기거나 지우게 한다.
            if (userGroupMapper.countChildGroups(id) > 0) {
                throw ApiException.conflict("GROUP_HAS_CHILDREN", "하위 그룹이 있어 삭제할 수 없습니다. 하위 그룹을 먼저 옮기거나 삭제하세요.");
            }
        }
        if (userGroupMapper.deleteGroup(id) == 0) {
            throw ApiException.notFound("그룹을 찾을 수 없습니다.");
        }
        events.publishEvent(AccessChangedEvent.all());
    }

    @Override
    public GroupDevicesResponse groupDevices(AppUserPrincipal actor, long id) {
        requireGroup(id);
        requireInScope(access.adminScope(actor), id);
        GroupDevicesResponse out = new GroupDevicesResponse();
        out.setGroupId(id);
        out.setAssignedMacs(userGroupMapper.selectGroupAssignedMacs(id));
        out.setUnassignedMacs(userGroupMapper.selectUnassignedMacs());
        Long parentId = userGroupMapper.findGroupParentId(id);
        out.setParentId(parentId);
        if (parentId != null) {
            List<String> cand = new ArrayList<>(userGroupMapper.selectGroupAssignedMacs(parentId));
            if (!access.adminScope(actor).all()) cand.retainAll(access.allowedMacs(actor));
            out.setCandidateMacs(cand);
        }
        return out;
    }

    @Override
    @Transactional
    public List<String> replaceGroupDevices(AppUserPrincipal actor, long id, List<String> macs) {
        requireGroup(id);
        AdminScope scope = access.adminScope(actor);
        requireInScope(scope, id);
        LinkedHashSet<String> clean = new LinkedHashSet<>(Values.macList(macs));
        List<String> current = userGroupMapper.selectGroupAssignedMacs(id);
        List<String> added = new ArrayList<>(clean);
        added.removeAll(current);
        List<String> removed = new ArrayList<>(current);
        removed.removeAll(clean);
        Long parentId = userGroupMapper.findGroupParentId(id);
        if (!added.isEmpty()) {
            List<String> grouped = userGroupMapper.selectGroupedMacs(added);
            if (!scope.all()) {
                // 새로 넣는 MAC은 자기가 볼 수 있는 센서이거나 어느 그룹에도 없는 센서여야 한다(다른 부서 센서 가져가기 차단).
                Set<String> allowed = access.allowedMacs(actor);
                for (String mac : grouped) {
                    if (!allowed.contains(mac)) {
                        throw ApiException.forbidden("FORBIDDEN_MAC", "다른 그룹에 배정된 센서는 추가할 수 없습니다: " + mac);
                    }
                }
            }
            if (parentId != null) {
                // 하위 그룹은 상위 그룹의 센서나 미배정 센서만 받는다(트리 밖 센서가 끼어들지 않게).
                Set<String> parentMacs = new LinkedHashSet<>(userGroupMapper.selectGroupAssignedMacs(parentId));
                for (String mac : grouped) {
                    if (!parentMacs.contains(mac)) {
                        throw ApiException.badRequest("하위 그룹에는 상위 그룹의 센서나 미배정 센서만 넣을 수 있습니다. "
                            + "다른 그룹에서 먼저 빼세요: " + mac);
                    }
                }
            }
        }
        userGroupMapper.deleteGroupDevices(id);
        for (String mac : clean) {
            deviceMapper.ensureDevice(mac);
            userGroupMapper.insertGroupDevice(id, mac);
        }
        // 하위 그룹으로 넣은 센서는 상위 그룹들의 직접 배정에서 뺀다(상위 그룹은 하위를 통해 계속 본다).
        moveOutOfAncestors(id, added);
        // 하위 그룹에서 뺀 센서는 상위 그룹으로 돌려준다(상위 그룹 범위에서 사라지지 않게).
        if (parentId != null && !removed.isEmpty()) {
            Set<String> stillUnder = new LinkedHashSet<>(userGroupMapper.selectSubtreeMacs(parentId));
            for (String mac : removed) {
                if (!stillUnder.contains(mac)) userGroupMapper.insertGroupDevice(parentId, mac);
            }
        }
        events.publishEvent(AccessChangedEvent.all());
        return new ArrayList<>(clean);
    }

    @Override
    @Transactional
    public void claimDevice(AppUserPrincipal actor, String mac, Long groupId) {
        AdminScope scope = access.adminScope(actor);
        if (!scope.all()) {
            if (access.allowedMacs(actor).contains(mac)) return;
            if (!userGroupMapper.selectGroupedMacs(List.of(mac)).isEmpty()) {
                throw ApiException.forbidden("FORBIDDEN_MAC",
                    "등록할 수 없는 센서입니다. 다른 그룹에 배정된 센서이면 관리자에게 요청하세요: " + mac);
            }
            if (groupId == null) {
                throw ApiException.badRequest("센서를 넣을 그룹을 고르세요.");
            }
            requireInScope(scope, groupId);
        }
        if (groupId == null) return;
        requireGroup(groupId);
        if (userGroupMapper.selectGroupAssignedMacs(groupId).contains(mac)) return;
        deviceMapper.ensureDevice(mac);
        userGroupMapper.insertGroupDevice(groupId, mac);
        moveOutOfAncestors(groupId, List.of(mac));
        events.publishEvent(AccessChangedEvent.all());
    }

    /** 센서를 그룹의 조상 그룹들 직접 배정에서 뺀다(트리 한 갈래에 센서가 한 곳만 있게). */
    private void moveOutOfAncestors(long groupId, List<String> macs) {
        if (macs.isEmpty()) return;
        List<Long> ancestors = new ArrayList<>();
        Long cur = userGroupMapper.findGroupParentId(groupId);
        int guard = 0;
        while (cur != null && guard++ < 100) {
            ancestors.add(cur);
            cur = userGroupMapper.findGroupParentId(cur);
        }
        if (!ancestors.isEmpty()) userGroupMapper.deleteGroupDevicesIn(ancestors, macs);
    }

    private static void requireInScope(AdminScope scope, long id) {
        if (!scope.contains(id)) {
            throw ApiException.forbidden("FORBIDDEN_SCOPE", "관리 범위 밖의 그룹입니다.");
        }
    }

    private static void requireStructureEditable(AdminScope scope, long id) {
        if (!scope.canEditStructure(id)) {
            throw ApiException.forbidden("FORBIDDEN_SCOPE", "자신의 소속 그룹과 범위 밖 그룹은 수정·삭제할 수 없습니다. 하위 그룹만 바꿀 수 있습니다.");
        }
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
