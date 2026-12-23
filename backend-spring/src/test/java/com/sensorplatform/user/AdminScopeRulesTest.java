package com.sensorplatform.user;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.sensorplatform.auth.service.SessionService;
import com.sensorplatform.common.error.ApiException;
import com.sensorplatform.common.security.AppUserPrincipal;
import com.sensorplatform.device.mapper.DeviceMapper;
import com.sensorplatform.system.service.AuditService;
import com.sensorplatform.user.dto.GroupSaveRequest;
import com.sensorplatform.user.dto.RoleSaveRequest;
import com.sensorplatform.user.dto.UserSaveRequest;
import com.sensorplatform.user.mapper.RoleMapper;
import com.sensorplatform.user.mapper.UserGroupMapper;
import com.sensorplatform.user.service.AccessControlService;
import com.sensorplatform.user.service.AdminScope;
import com.sensorplatform.user.service.impl.GroupAdminServiceImpl;
import com.sensorplatform.user.service.impl.RoleServiceImpl;
import com.sensorplatform.user.service.impl.UserAdminServiceImpl;
import com.sensorplatform.user.vo.RoleVO;
import com.sensorplatform.user.vo.SensorGroupVO;
import com.sensorplatform.user.vo.UserVO;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;

/**
 * 관리자 메뉴 권한 위임의 범위·권한 상승 방지 규칙.
 *
 * 그룹 트리: 회사(1) ─ 부서1(10) ─ 부서1-A(11), 부서2(20).
 * 부서1 관리자(id 100, DEPT_MANAGER)는 부서1 소속이고 범위는 {10, 11}.
 */
class AdminScopeRulesTest {

    private static final AppUserPrincipal ADMIN = new AppUserPrincipal(1, "admin", "관리자", "ADMIN", true);
    private static final AppUserPrincipal MANAGER = new AppUserPrincipal(100, "mgr1", "부서1 관리자", "DEPT_MANAGER", true);
    private static final AdminScope MANAGER_SCOPE = new AdminScope(false, Set.of(10L, 11L), Set.of(10L));

    private RoleMapper roleMapper;
    private RoleServiceImpl roles;
    private UserGroupMapper ugm;
    private AccessControlService access;
    private UserAdminServiceImpl users;
    private GroupAdminServiceImpl groups;

    @BeforeEach
    void setUp() {
        roleMapper = mock(RoleMapper.class);
        role("ADMIN", true, true, true, List.of());
        role("OPERATOR", true, false, true, List.of("site", "monitor"));
        role("VIEWER", true, false, false, List.of("site"));
        role("DEPT_MANAGER", false, false, true, List.of("site", "settings.devices", "admin.users", "admin.groups"));
        role("DEPT_OPERATOR", false, false, true, List.of("site", "settings.devices"));
        roles = new RoleServiceImpl(roleMapper, mock(ApplicationEventPublisher.class));

        ugm = mock(UserGroupMapper.class);
        access = mock(AccessControlService.class);
        when(access.adminScope(ADMIN)).thenReturn(new AdminScope(true, Set.of(), Set.of()));
        when(access.adminScope(MANAGER)).thenReturn(MANAGER_SCOPE);
        users = new UserAdminServiceImpl(ugm, mock(PasswordEncoder.class), mock(SessionService.class), roles,
            mock(AuditService.class), access, mock(ApplicationEventPublisher.class));
        groups = new GroupAdminServiceImpl(ugm, mock(DeviceMapper.class), access, mock(ApplicationEventPublisher.class));
        when(ugm.countGroupById(anyLong())).thenReturn(1);
    }

    private void role(String code, boolean system, boolean admin, boolean op, List<String> pages) {
        RoleVO r = new RoleVO();
        r.setCode(code);
        r.setName(code);
        r.setIsSystem(system);
        r.setIsAdmin(admin);
        r.setCanOperate(op);
        when(roleMapper.findRoleByCode(code)).thenReturn(r);
        when(roleMapper.selectPagesByRole(code)).thenReturn(pages);
    }

    private static UserVO user(long id, String role) {
        UserVO u = new UserVO();
        u.setId(id);
        u.setUsername("u" + id);
        u.setRole(role);
        u.setEnabled(true);
        return u;
    }

    private static SensorGroupVO link(long userId, long groupId) {
        SensorGroupVO g = new SensorGroupVO();
        g.setUserId(userId);
        g.setId(groupId);
        return g;
    }

    private static SensorGroupVO group(long id) {
        SensorGroupVO g = new SensorGroupVO();
        g.setId(id);
        return g;
    }

    private static void assertForbidden(Runnable r) {
        ApiException ex = assertThrows(ApiException.class, r::run);
        assertEquals(HttpStatus.FORBIDDEN, ex.getStatus());
    }

    // ---------------- 역할 범위

    @Test
    void roleWithinComparesPagesAndOperate() {
        assertTrue(roles.roleWithin("VIEWER", MANAGER));
        assertTrue(roles.roleWithin("DEPT_OPERATOR", MANAGER));
        assertTrue(roles.roleWithin("DEPT_MANAGER", MANAGER));
        assertFalse(roles.roleWithin("OPERATOR", MANAGER), "monitor 페이지가 없으므로 줄 수 없다");
        assertFalse(roles.roleWithin("ADMIN", MANAGER));
        assertTrue(roles.roleWithin("ADMIN", ADMIN));
    }

    @Test
    void managerCannotCreateRoleBeyondOwnPages() {
        RoleSaveRequest req = new RoleSaveRequest();
        req.setCode("BIG");
        req.setName("큰 역할");
        req.setAllowedPages(List.of("site", "admin.roles"));
        assertForbidden(() -> roles.createRole(MANAGER, req));
    }

    @Test
    void managerCannotEditSystemOrOwnRole() {
        RoleSaveRequest req = new RoleSaveRequest();
        req.setName("x");
        assertForbidden(() -> roles.updateRole(MANAGER, "VIEWER", req));
        assertForbidden(() -> roles.updateRole(MANAGER, "DEPT_MANAGER", req));
        assertForbidden(() -> roles.deleteRole(MANAGER, "DEPT_MANAGER"));
    }

    // ---------------- 사용자

    @Test
    void managerSeesOnlySelfAndManageableUsers() {
        List<UserVO> all = new ArrayList<>(List.of(
            user(1, "ADMIN"), user(100, "DEPT_MANAGER"), user(101, "VIEWER"), user(102, "VIEWER"),
            user(103, "OPERATOR"), user(104, "VIEWER")));
        when(ugm.selectAllUsers()).thenReturn(all);
        when(ugm.selectAllUserGroupLinks()).thenReturn(List.of(
            link(100, 10), link(101, 11), link(102, 20), link(103, 10), link(104, 10), link(104, 20)));
        List<Long> ids = users.listUsers(MANAGER).stream().map(UserVO::getId).toList();
        // 101: 부서1-A VIEWER(관리 가능). 102: 부서2. 103: 더 큰 역할. 104: 부서2에도 소속. 1: ADMIN.
        assertEquals(List.of(100L, 101L), ids);
    }

    @Test
    void managerCannotCreateUserWithBiggerRoleOrOutsideGroup() {
        UserSaveRequest big = new UserSaveRequest();
        big.setUsername("x1");
        big.setPassword("password123!");
        big.setRole("OPERATOR");
        big.setGroupIds(List.of(11L));
        assertForbidden(() -> users.createUser(MANAGER, big));

        UserSaveRequest outside = new UserSaveRequest();
        outside.setUsername("x2");
        outside.setPassword("password123!");
        outside.setRole("VIEWER");
        outside.setGroupIds(List.of(20L));
        assertForbidden(() -> users.createUser(MANAGER, outside));

        UserSaveRequest none = new UserSaveRequest();
        none.setUsername("x3");
        none.setPassword("password123!");
        none.setRole("VIEWER");
        assertForbidden(() -> users.createUser(MANAGER, none));
        verify(ugm, never()).insertUser(any());
    }

    @Test
    void managerCannotChangeOwnRoleOrGroups() {
        when(ugm.findUserForUpdate(100)).thenReturn(user(100, "DEPT_MANAGER"));
        when(ugm.selectUserGroups(100)).thenReturn(List.of(group(10)));
        UserSaveRequest req = new UserSaveRequest();
        req.setRole("DEPT_MANAGER");
        req.setGroupIds(List.of(10L, 11L));
        assertForbidden(() -> users.updateUser(MANAGER, 100, req, "127.0.0.1"));

        // 같은 값으로 보내는 저장(표시 이름만 변경)은 된다.
        UserSaveRequest same = new UserSaveRequest();
        same.setDisplayName("새 이름");
        same.setRole("DEPT_MANAGER");
        same.setEnabled(true);
        same.setGroupIds(List.of(10L));
        users.updateUser(MANAGER, 100, same, "127.0.0.1");
        verify(ugm).updateUserDisplayName(100, "새 이름");
        verify(ugm, never()).updateUserRole(anyLong(), eq("VIEWER"));
    }

    @Test
    void managerCannotEditUserOutsideScope() {
        when(ugm.findUserForUpdate(102)).thenReturn(user(102, "VIEWER"));
        when(ugm.selectUserGroups(102)).thenReturn(List.of(group(20)));
        UserSaveRequest req = new UserSaveRequest();
        req.setDisplayName("x");
        assertForbidden(() -> users.updateUser(MANAGER, 102, req, "127.0.0.1"));
        assertForbidden(() -> users.resetPassword(MANAGER, 102, "password123!"));
    }

    // ---------------- 그룹

    @Test
    void managerGroupStructureRules() {
        GroupSaveRequest top = new GroupSaveRequest();
        top.setName("새 최상위");
        assertForbidden(() -> groups.createGroup(MANAGER, top));

        GroupSaveRequest rename = new GroupSaveRequest();
        rename.setName("이름 변경");
        assertForbidden(() -> groups.updateGroup(MANAGER, 10, rename));   // 소속 그룹 자체
        assertForbidden(() -> groups.updateGroup(MANAGER, 20, rename));   // 범위 밖
        groups.updateGroup(MANAGER, 11, rename);                           // 하위 그룹
        verify(ugm).updateGroupName(11, "이름 변경");

        GroupSaveRequest move = new GroupSaveRequest();
        move.setParentId(null);
        assertForbidden(() -> groups.updateGroup(MANAGER, 11, move));     // 최상위로 빼내기
        assertForbidden(() -> groups.deleteGroup(MANAGER, 10));
    }

    @Test
    void managerCannotTakeOtherDepartmentSensor() {
        when(ugm.selectGroupAssignedMacs(11)).thenReturn(List.of("AA:00:00:00:00:01"));
        when(access.allowedMacs(MANAGER)).thenReturn(Set.of("AA:00:00:00:00:01"));
        when(ugm.selectGroupedMacs(any())).thenReturn(List.of("BB:00:00:00:00:02"));
        assertForbidden(() -> groups.replaceGroupDevices(MANAGER, 11, List.of("AA:00:00:00:00:01", "BB:00:00:00:00:02")));

        // 어느 그룹에도 없는 새 센서는 가져올 수 있다.
        when(ugm.selectGroupedMacs(any())).thenReturn(List.of());
        List<String> saved = groups.replaceGroupDevices(MANAGER, 11, List.of("AA:00:00:00:00:01", "CC:00:00:00:00:03"));
        assertEquals(2, saved.size());
    }

    // ---------------- 장치 등록

    @Test
    void claimDeviceRules() {
        when(access.allowedMacs(MANAGER)).thenReturn(Set.of("AA:00:00:00:00:01"));
        // 볼 수 있는 센서는 그룹 없이 수정 가능
        groups.claimDevice(MANAGER, "AA:00:00:00:00:01", null);
        // 다른 그룹 센서는 거절
        when(ugm.selectGroupedMacs(any())).thenReturn(List.of("BB:00:00:00:00:02"));
        assertForbidden(() -> groups.claimDevice(MANAGER, "BB:00:00:00:00:02", 11L));
        // 미배정 센서: 그룹 없음 400, 범위 밖 그룹 403, 범위 안 그룹이면 배정
        when(ugm.selectGroupedMacs(any())).thenReturn(List.of());
        ApiException noGroup = assertThrows(ApiException.class, () -> groups.claimDevice(MANAGER, "CC:00:00:00:00:03", null));
        assertEquals(HttpStatus.BAD_REQUEST, noGroup.getStatus());
        assertForbidden(() -> groups.claimDevice(MANAGER, "CC:00:00:00:00:03", 20L));
        groups.claimDevice(MANAGER, "CC:00:00:00:00:03", 11L);
        verify(ugm).insertGroupDevice(11L, "CC:00:00:00:00:03");
    }
}
