package com.sensorplatform.user.service.impl;

import com.sensorplatform.auth.service.SessionService;
import com.sensorplatform.common.error.ApiException;
import com.sensorplatform.common.security.AppUserPrincipal;
import com.sensorplatform.common.support.Values;
import com.sensorplatform.system.service.AuditService;
import com.sensorplatform.user.dto.UserCreateResponse;
import com.sensorplatform.user.dto.UserSaveRequest;
import com.sensorplatform.user.event.AccessChangedEvent;
import com.sensorplatform.user.mapper.UserGroupMapper;
import com.sensorplatform.user.service.AccessControlService;
import com.sensorplatform.user.service.AdminScope;
import com.sensorplatform.user.service.RoleService;
import com.sensorplatform.user.service.UserAdminService;
import com.sensorplatform.user.vo.SensorGroupVO;
import com.sensorplatform.user.vo.UserVO;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** {@link UserAdminService} 구현. */
@Service("userAdminService")
public class UserAdminServiceImpl implements UserAdminService {

    private final UserGroupMapper userGroupMapper;
    private final PasswordEncoder passwordEncoder;
    private final SessionService sessionService;
    private final RoleService roleService;
    private final AuditService auditService;
    private final AccessControlService access;
    private final ApplicationEventPublisher events;

    public UserAdminServiceImpl(UserGroupMapper userGroupMapper, PasswordEncoder passwordEncoder,
                                SessionService sessionService, RoleService roleService, AuditService auditService,
                                AccessControlService access, ApplicationEventPublisher events) {
        this.userGroupMapper = userGroupMapper;
        this.passwordEncoder = passwordEncoder;
        this.sessionService = sessionService;
        this.roleService = roleService;
        this.auditService = auditService;
        this.access = access;
        this.events = events;
    }

    @Override
    public List<UserVO> listUsers(AppUserPrincipal actor) {
        List<UserVO> users = userGroupMapper.selectAllUsers();
        Map<Long, List<SensorGroupVO>> groupsByUser = new LinkedHashMap<>();
        for (SensorGroupVO g : userGroupMapper.selectAllUserGroupLinks()) {
            groupsByUser.computeIfAbsent(g.getUserId(), k -> new ArrayList<>()).add(g);
        }
        Instant now = Instant.now();
        for (UserVO u : users) {
            u.setGroups(groupsByUser.getOrDefault(u.getId(), new ArrayList<>()));
            u.setLocked(u.getLockedUntil() != null && u.getLockedUntil().toInstant().isAfter(now));
        }
        AdminScope scope = access.adminScope(actor);
        if (!scope.all()) {
            users.removeIf(u -> u.getId() != actor.getId() && !manageable(actor, scope, u.getRole(), groupIdsOf(u.getGroups())));
        }
        return users;
    }

    @Override
    @Transactional
    public UserCreateResponse createUser(AppUserPrincipal actor, UserSaveRequest req) {
        String username = Values.str(req.getUsername());
        String password = req.getPassword() == null ? "" : req.getPassword();
        String displayName = Values.str(req.getDisplayName());
        String role = Values.str(req.getRole()).toUpperCase();
        if (username.isEmpty() || username.length() > 64) {
            throw ApiException.badRequest("username은 1~64자여야 합니다.");
        }
        if (!username.matches("^[A-Za-z0-9._@-]{1,64}$")) {
            throw ApiException.badRequest("username은 영문·숫자·._@- 만 사용할 수 있습니다.");
        }
        Values.checkPassword(password, "비밀번호");
        if (displayName.length() > 100) {
            throw ApiException.badRequest("표시 이름은 100자 이하여야 합니다.");
        }
        if (!roleService.roleExists(role)) {
            throw ApiException.badRequest("존재하지 않는 역할입니다: " + role);
        }
        List<Long> groupIds = groupIds(req.getGroupIds());
        AdminScope scope = access.adminScope(actor);
        if (!scope.all()) {
            requireGrantable(actor, scope, role, groupIds);
        }

        UserVO row = new UserVO();
        row.setUsername(username);
        row.setPasswordHash(passwordEncoder.encode(password));
        row.setDisplayName(displayName);
        row.setRole(role);
        userGroupMapper.insertUser(row);
        long newId = row.getId();

        replaceUserGroups(newId, groupIds);

        UserCreateResponse out = new UserCreateResponse();
        out.setId(newId);
        out.setUsername(username);
        out.setDisplayName(displayName);
        out.setRole(role);
        out.setGroupIds(groupIds);
        return out;
    }

    @Override
    @Transactional
    public boolean updateUser(AppUserPrincipal admin, long id, UserSaveRequest req, String ip) {
        // 동시 수정으로 마지막 관리자가 사라지지 않도록 대상 사용자 행을 잠근다.
        UserVO found = userGroupMapper.findUserForUpdate(id);
        if (found == null) {
            throw ApiException.notFound("사용자를 찾을 수 없습니다.");
        }
        String targetUsername = found.getUsername();
        String oldRole = found.getRole();
        boolean oldEnabled = found.getEnabled() == null || found.getEnabled();
        String newRole = req.has("role") ? Values.str(req.getRole()).toUpperCase() : oldRole;
        boolean newEnabled = req.has("enabled") && req.getEnabled() != null ? req.getEnabled() : oldEnabled;
        if (!roleService.roleExists(newRole)) {
            throw ApiException.badRequest("존재하지 않는 역할입니다: " + newRole);
        }
        AdminScope scope = access.adminScope(admin);
        if (!scope.all()) {
            List<Long> curGroups = groupIdsOf(userGroupMapper.selectUserGroups(id));
            List<Long> newGroups = req.has("groupIds") ? groupIds(req.getGroupIds()) : curGroups;
            if (id == admin.getId()) {
                // 자기 자신은 표시 이름만 바꾼다(역할·그룹·사용 여부는 다른 관리자가 바꾼다).
                if (!newRole.equals(oldRole) || newEnabled != oldEnabled
                        || !new LinkedHashSet<>(newGroups).equals(new LinkedHashSet<>(curGroups))) {
                    throw ApiException.forbidden("FORBIDDEN_SCOPE", "자신의 역할·소속 그룹·사용 여부는 바꿀 수 없습니다.");
                }
            } else {
                if (!manageable(admin, scope, oldRole, curGroups)) {
                    throw outOfScope();
                }
                requireGrantable(admin, scope, newRole, newGroups);
            }
        }
        // 마지막 활성 ADMIN 보호: 유일한 ADMIN을 강등·비활성화하면 409 거절
        boolean losesAdmin = "ADMIN".equals(oldRole) && oldEnabled && (!"ADMIN".equals(newRole) || !newEnabled);
        if (losesAdmin && userGroupMapper.countOtherActiveAdmins(id) == 0) {
            throw ApiException.conflict("LAST_ADMIN", "마지막 활성 관리자(ADMIN)는 강등하거나 비활성화할 수 없습니다.");
        }
        Map<String, Object> changes = new LinkedHashMap<>();
        if (req.has("displayName")) {
            String dn = Values.str(req.getDisplayName());
            if (dn.length() > 100) throw ApiException.badRequest("표시 이름은 100자 이하여야 합니다.");
            userGroupMapper.updateUserDisplayName(id, dn);
            changes.put("displayName", dn);
        }
        if (req.has("role")) {
            userGroupMapper.updateUserRole(id, newRole);
            changes.put("role", newRole);
        }
        if (req.has("enabled")) {
            userGroupMapper.updateUserEnabled(id, newEnabled);
            changes.put("enabled", newEnabled);
        }
        if (Boolean.TRUE.equals(req.getUnlock())) {
            userGroupMapper.unlockUser(id);
            changes.put("unlock", true);
        }
        if (req.has("groupIds")) {
            List<Long> groupIds = groupIds(req.getGroupIds());
            replaceUserGroups(id, groupIds);
            changes.put("groupIds", groupIds);
        }
        changes.put("userId", id);
        // 권한·계정 상태가 바뀌면 이전 권한이 세션에 남지 않도록 기존 세션을 모두 끝낸다.
        boolean sessionsInvalidated = false;
        if (!newRole.equals(oldRole) || newEnabled != oldEnabled) {
            sessionService.invalidateUser(targetUsername);
            sessionsInvalidated = true;
        }
        if (sessionsInvalidated || req.has("groupIds")) {
            events.publishEvent(AccessChangedEvent.ofUser(targetUsername));
        }
        changes.put("sessionsInvalidated", sessionsInvalidated);
        auditService.record(admin.getId(), admin.getUsername(), "USER_UPDATE", "", changes, ip);
        return sessionsInvalidated;
    }

    @Override
    public void resetPassword(AppUserPrincipal actor, long id, String newPassword) {
        String pw = newPassword == null ? "" : newPassword;
        Values.checkPassword(pw, "초기화 비밀번호");
        AdminScope scope = access.adminScope(actor);
        if (!scope.all()) {
            UserVO found = userGroupMapper.findUserForUpdate(id);
            if (found == null) {
                throw ApiException.notFound("사용자를 찾을 수 없습니다.");
            }
            if (id == actor.getId()) {
                throw ApiException.forbidden("FORBIDDEN_SCOPE", "자신의 비밀번호는 내 계정에서 바꿉니다.");
            }
            if (!manageable(actor, scope, found.getRole(), groupIdsOf(userGroupMapper.selectUserGroups(id)))) {
                throw outOfScope();
            }
        }
        int updated = userGroupMapper.resetUserPassword(id, passwordEncoder.encode(pw));
        if (updated == 0) {
            throw ApiException.notFound("사용자를 찾을 수 없습니다.");
        }
        String username = userGroupMapper.findUsernameById(id);
        sessionService.invalidateUser(username);
        if (username != null && !username.isBlank()) {
            events.publishEvent(AccessChangedEvent.ofUser(username));
        }
    }

    /**
     * 관리자가 아닌 요청자가 이 사용자를 관리할 수 있는지:
     * 소속 그룹이 1개 이상이고 모두 요청자 범위 안이며, 역할이 요청자 범위 안(ADMIN·더 큰 역할 제외).
     */
    private boolean manageable(AppUserPrincipal actor, AdminScope scope, String role, List<Long> groups) {
        return scope.containsAll(groups) && roleService.roleWithin(role, actor);
    }

    /** 관리자가 아닌 요청자가 주려는 역할·그룹이 범위 안인지 검사한다. */
    private void requireGrantable(AppUserPrincipal actor, AdminScope scope, String role, List<Long> groups) {
        if (!roleService.roleWithin(role, actor)) {
            throw ApiException.forbidden("FORBIDDEN_SCOPE", "자신보다 권한이 큰 역할은 줄 수 없습니다: " + role);
        }
        if (!scope.containsAll(groups)) {
            throw ApiException.forbidden("FORBIDDEN_SCOPE", "자신의 소속 그룹(하위 그룹 포함) 중에서 1개 이상 골라야 합니다.");
        }
    }

    private static ApiException outOfScope() {
        return ApiException.forbidden("FORBIDDEN_SCOPE", "관리 범위 밖의 사용자입니다.");
    }

    private static List<Long> groupIdsOf(List<SensorGroupVO> groups) {
        List<Long> out = new ArrayList<>();
        if (groups != null) {
            for (SensorGroupVO g : groups) out.add(g.getId());
        }
        return out;
    }

    /** 사용자의 그룹 배정을 지운 뒤 다시 넣는다. */
    private void replaceUserGroups(long userId, List<Long> groupIds) {
        userGroupMapper.deleteUserGroups(userId);
        for (Long gid : new LinkedHashSet<>(groupIds)) {
            userGroupMapper.insertUserGroup(userId, gid);
        }
    }

    /** 그룹 ID 목록(빈 값 제외, 중복 제거, 순서 유지). */
    private static List<Long> groupIds(List<Long> raw) {
        LinkedHashSet<Long> out = new LinkedHashSet<>();
        if (raw != null) {
            for (Long v : raw) {
                if (v != null) out.add(v);
            }
        }
        return new ArrayList<>(out);
    }
}
