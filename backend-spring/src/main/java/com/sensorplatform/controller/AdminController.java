package com.sensorplatform.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sensorplatform.error.ApiException;
import com.sensorplatform.mapper.DeviceMapper;
import com.sensorplatform.mapper.SystemMapper;
import com.sensorplatform.mapper.UserGroupMapper;
import com.sensorplatform.security.AppUserPrincipal;
import com.sensorplatform.service.AccessControlService;
import com.sensorplatform.service.AuditService;
import com.sensorplatform.service.RoleService;
import com.sensorplatform.service.SessionService;
import com.sensorplatform.support.Values;
import jakarta.servlet.http.HttpServletRequest;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 관리자 전용 사용자·계층형 센서 그룹·감사 로그 관리 API 컨트롤러({@code /api/admin}).
 * <p>
 * URL 보안 규칙({@code SecurityConfig})으로 {@code ROLE_ADMIN}만 접근 가능하며,
 * 역할/활성화 변경 및 비밀번호 초기화 시 기존 세션을 즉시 강제 종료하고 모든 변경을 {@code audit_log}에 기록한다.
 */
@RestController
@RequestMapping("/api/admin")
public class AdminController {

    private final UserGroupMapper userGroupMapper;
    private final DeviceMapper deviceMapper;
    private final SystemMapper systemMapper;
    private final PasswordEncoder passwordEncoder;
    private final AuditService auditService;
    private final ObjectMapper objectMapper;
    private final SessionService sessionService;
    private final RoleService roleService;

    public AdminController(
            UserGroupMapper userGroupMapper,
            DeviceMapper deviceMapper,
            SystemMapper systemMapper,
            PasswordEncoder passwordEncoder,
            AuditService auditService,
            ObjectMapper objectMapper,
            SessionService sessionService,
            RoleService roleService) {
        this.userGroupMapper = userGroupMapper;
        this.deviceMapper = deviceMapper;
        this.systemMapper = systemMapper;
        this.passwordEncoder = passwordEncoder;
        this.auditService = auditService;
        this.objectMapper = objectMapper;
        this.sessionService = sessionService;
        this.roleService = roleService;
    }

    // ---------------- 사용자 관리 ----------------
    /** 전체 사용자 목록을 배정 그룹 및 현재 잠금 여부({@code locked})와 함께 조회한다. */
    @GetMapping("/users")
    public Map<String, Object> listUsers() {
        List<Map<String, Object>> users = userGroupMapper.selectAllUsers();
        List<Map<String, Object>> links = userGroupMapper.selectAllUserGroupLinks();
        Map<Long, List<Map<String, Object>>> groupsByUser = new LinkedHashMap<>();
        for (Map<String, Object> l : links) {
            long uid = ((Number) l.get("userId")).longValue();
            groupsByUser.computeIfAbsent(uid, k -> new ArrayList<>())
                .add(Map.of("id", l.get("groupId"), "name", l.get("groupName")));
        }
        Instant now = Instant.now();
        for (Map<String, Object> u : users) {
            long uid = ((Number) u.get("id")).longValue();
            u.put("groups", groupsByUser.getOrDefault(uid, List.of()));
            Object lu = u.get("lockedUntil");
            boolean locked = false;
            if (lu instanceof Timestamp ts) locked = ts.toInstant().isAfter(now);
            else if (lu instanceof java.time.LocalDateTime ldt) locked = Timestamp.valueOf(ldt).toInstant().isAfter(now);
            u.put("locked", locked);
        }
        return Map.of("items", users);
    }

    /** 신규 사용자를 생성하고 초기 센서 그룹을 배정한다(비밀번호 BCrypt 해싱 + 감사 로그 기록). */
    @PostMapping("/users")
    @Transactional
    public Map<String, Object> createUser(
            @AuthenticationPrincipal AppUserPrincipal admin,
            @RequestBody Map<String, Object> body,
            HttpServletRequest req) {
        String username = str(body.get("username"));
        String password = body.get("password") == null ? "" : String.valueOf(body.get("password"));
        String displayName = str(body.get("displayName"));
        String role = str(body.get("role")).toUpperCase();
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

        Map<String, Object> param = new HashMap<>();
        param.put("username", username);
        param.put("passwordHash", passwordEncoder.encode(password));
        param.put("displayName", displayName);
        param.put("role", role);
        userGroupMapper.insertUser(param);
        long newId = ((Number) param.get("id")).longValue();

        List<Long> groupIds = toLongList(body.get("groupIds"));
        replaceUserGroups(newId, groupIds);

        auditService.record(admin, "USER_CREATE", "", Map.of("userId", newId, "username", username, "role", role, "groupIds", groupIds), req);
        return Map.of("id", newId, "username", username, "displayName", displayName, "role", role, "groupIds", groupIds);
    }

    /**
     * 사용자 정보(표시명·역할·활성 여부·잠금 해제·배정 그룹)를 수정한다.
     * <p>
     * 마지막 활성 {@code ADMIN} 강등/비활성화를 트랜잭션 잠금({@code FOR UPDATE})으로 차단하며,
     * 역할 또는 활성화 상태가 변경되면 해당 사용자의 기존 세션을 모두 무효화한다.
     */
    @PatchMapping("/users/{id}")
    @Transactional
    public Map<String, Object> updateUser(
            @AuthenticationPrincipal AppUserPrincipal admin,
            @PathVariable("id") long id,
            @RequestBody Map<String, Object> body,
            HttpServletRequest req) {
        // 동시 수정으로 마지막 관리자가 사라지지 않도록 대상 사용자 행을 잠근다.
        Map<String, Object> found = userGroupMapper.findUserForUpdate(id);
        if (found == null) {
            throw ApiException.notFound("사용자를 찾을 수 없습니다.");
        }
        String targetUsername = String.valueOf(found.get("username"));
        String oldRole = String.valueOf(found.get("role"));
        boolean oldEnabled = Values.bool(found.get("enabled"), true);
        String newRole = body.containsKey("role") ? str(body.get("role")).toUpperCase() : oldRole;
        boolean newEnabled = body.containsKey("enabled") ? Values.bool(body.get("enabled"), oldEnabled) : oldEnabled;
        if (!roleService.roleExists(newRole)) {
            throw ApiException.badRequest("존재하지 않는 역할입니다: " + newRole);
        }
        // 마지막 활성 ADMIN 보호: 본인 또는 타 관리자가 유일한 ADMIN을 강등·비활성화하면 409 거절
        boolean losesAdmin = "ADMIN".equals(oldRole) && oldEnabled && (!"ADMIN".equals(newRole) || !newEnabled);
        if (losesAdmin && userGroupMapper.countOtherActiveAdmins(id) == 0) {
            throw ApiException.conflict("LAST_ADMIN", "마지막 활성 관리자(ADMIN)는 강등하거나 비활성화할 수 없습니다.");
        }
        Map<String, Object> changes = new LinkedHashMap<>();
        if (body.containsKey("displayName")) {
            String dn = str(body.get("displayName"));
            if (dn.length() > 100) throw ApiException.badRequest("표시 이름은 100자 이하여야 합니다.");
            userGroupMapper.updateUserDisplayName(id, dn);
            changes.put("displayName", dn);
        }
        if (body.containsKey("role")) {
            userGroupMapper.updateUserRole(id, newRole);
            changes.put("role", newRole);
        }
        if (body.containsKey("enabled")) {
            userGroupMapper.updateUserEnabled(id, newEnabled);
            changes.put("enabled", newEnabled);
        }
        if (Boolean.TRUE.equals(body.get("unlock"))) {
            userGroupMapper.unlockUser(id);
            changes.put("unlock", true);
        }
        if (body.containsKey("groupIds")) {
            List<Long> groupIds = toLongList(body.get("groupIds"));
            replaceUserGroups(id, groupIds);
            changes.put("groupIds", groupIds);
        }
        changes.put("userId", id);
        // 권한·계정 상태 변경 직후 이전 Principal이 세션에 남지 않도록 모든 기존 세션을 강제 종료한다.
        boolean sessionsInvalidated = false;
        if (!newRole.equals(oldRole) || newEnabled != oldEnabled) {
            sessionService.invalidateUser(targetUsername);
            sessionsInvalidated = true;
        }
        changes.put("sessionsInvalidated", sessionsInvalidated);
        auditService.record(admin, "USER_UPDATE", "", changes, req);
        return Map.of("ok", true, "id", id, "sessionsInvalidated", sessionsInvalidated);
    }

    /** 관리자가 특정 사용자의 비밀번호를 강제 초기화하고 잠금 해제 및 기존 세션을 모두 종료한다. */
    @PostMapping("/users/{id}/reset-password")
    public Map<String, Object> resetPassword(
            @AuthenticationPrincipal AppUserPrincipal admin,
            @PathVariable("id") long id,
            @RequestBody Map<String, Object> body,
            HttpServletRequest req) {
        String newPassword = body.get("newPassword") == null ? "" : String.valueOf(body.get("newPassword"));
        Values.checkPassword(newPassword, "초기화 비밀번호");
        int updated = userGroupMapper.resetUserPassword(id, passwordEncoder.encode(newPassword));
        if (updated == 0) {
            throw ApiException.notFound("사용자를 찾을 수 없습니다.");
        }
        String uname = userGroupMapper.findUsernameById(id);
        sessionService.invalidateUser(uname);
        auditService.record(admin, "USER_RESET_PASSWORD", "", Map.of("userId", id), req);
        return Map.of("ok", true, "id", id);
    }

    // ---------------- 계층형 센서 그룹 관리 ----------------
    /** 전체 센서 그룹 트리 목록(장치 수·사용자 수 포함)을 조회한다. */
    @GetMapping("/groups")
    public Map<String, Object> listGroups() {
        return Map.of("items", userGroupMapper.selectAllGroups());
    }

    /** 신규 센서 그룹을 생성한다(상위 그룹 지정 가능). */
    @PostMapping("/groups")
    public Map<String, Object> createGroup(
            @AuthenticationPrincipal AppUserPrincipal admin,
            @RequestBody Map<String, Object> body,
            HttpServletRequest req) {
        String name = str(body.get("name"));
        String desc = str(body.get("description"));
        Long parentId = toNullableLong(body.get("parentId"));
        if (name.isEmpty() || name.length() > 100) {
            throw ApiException.badRequest("그룹 이름은 1~100자여야 합니다.");
        }
        if (desc.length() > 300) {
            throw ApiException.badRequest("그룹 설명은 300자 이하여야 합니다.");
        }
        if (parentId != null && userGroupMapper.countGroupById(parentId) == 0) {
            throw ApiException.badRequest("상위 그룹을 찾을 수 없습니다.");
        }
        Map<String, Object> param = new HashMap<>();
        param.put("parentId", parentId);
        param.put("name", name);
        param.put("description", desc);
        userGroupMapper.insertGroup(param);
        long id = ((Number) param.get("id")).longValue();

        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("groupId", id);
        detail.put("name", name);
        detail.put("parentId", parentId);
        auditService.record(admin, "GROUP_CREATE", "", detail, req);
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("id", id);
        res.put("parentId", parentId);
        res.put("name", name);
        res.put("description", desc);
        return res;
    }

    /** 센서 그룹의 이름·설명·상위 그룹을 수정한다(상위 변경 시 순환 계층 구조 차단). */
    @PatchMapping("/groups/{id}")
    public Map<String, Object> updateGroup(
            @AuthenticationPrincipal AppUserPrincipal admin,
            @PathVariable("id") long id,
            @RequestBody Map<String, Object> body,
            HttpServletRequest req) {
        if (userGroupMapper.countGroupById(id) == 0) {
            throw ApiException.notFound("그룹을 찾을 수 없습니다.");
        }
        if (body.containsKey("name")) {
            String name = str(body.get("name"));
            if (name.isEmpty() || name.length() > 100) throw ApiException.badRequest("그룹 이름은 1~100자여야 합니다.");
            userGroupMapper.updateGroupName(id, name);
        }
        if (body.containsKey("description")) {
            String d = str(body.get("description"));
            if (d.length() > 300) throw ApiException.badRequest("그룹 설명은 300자 이하여야 합니다.");
            userGroupMapper.updateGroupDescription(id, d);
        }
        if (body.containsKey("parentId")) {
            Long parentId = toNullableLong(body.get("parentId"));
            if (parentId != null && parentId == id) {
                throw ApiException.badRequest("자기 자신을 상위 그룹으로 지정할 수 없습니다.");
            }
            if (parentId != null && createsCycle(id, parentId)) {
                throw ApiException.badRequest("순환 계층 구조는 허용되지 않습니다.");
            }
            userGroupMapper.updateGroupParent(id, parentId);
        }
        auditService.record(admin, "GROUP_UPDATE", "", Map.of("groupId", id), req);
        return Map.of("ok", true, "id", id);
    }

    /** 센서 그룹을 삭제한다(하위 그룹·연결 매핑은 DB FK 정책에 따라 처리). */
    @DeleteMapping("/groups/{id}")
    public Map<String, Object> deleteGroup(
            @AuthenticationPrincipal AppUserPrincipal admin,
            @PathVariable("id") long id,
            HttpServletRequest req) {
        if (userGroupMapper.deleteGroup(id) == 0) {
            throw ApiException.notFound("그룹을 찾을 수 없습니다.");
        }
        auditService.record(admin, "GROUP_DELETE", "", Map.of("groupId", id), req);
        return Map.of("ok", true, "id", id);
    }

    /** 특정 그룹에 배정된 MAC 목록과 아직 어떤 그룹에도 속하지 않은 미배정 MAC 목록을 조회한다. */
    @GetMapping("/groups/{id}/devices")
    public Map<String, Object> getGroupDevices(@PathVariable("id") long id) {
        if (userGroupMapper.countGroupById(id) == 0) {
            throw ApiException.notFound("그룹을 찾을 수 없습니다.");
        }
        List<String> assigned = userGroupMapper.selectGroupAssignedMacs(id);
        List<String> unassigned = userGroupMapper.selectUnassignedMacs();
        return Map.of("groupId", id, "assignedMacs", assigned, "unassignedMacs", unassigned);
    }

    /** 특정 그룹에 배정된 센서 MAC 목록을 전체 교체한다(미등록 MAC은 {@code device}에 자동 생성). */
    @PutMapping("/groups/{id}/devices")
    @Transactional
    public Map<String, Object> replaceGroupDevices(
            @AuthenticationPrincipal AppUserPrincipal admin,
            @PathVariable("id") long id,
            @RequestBody Map<String, Object> body,
            HttpServletRequest req) {
        if (userGroupMapper.countGroupById(id) == 0) {
            throw ApiException.notFound("그룹을 찾을 수 없습니다.");
        }
        Set<String> cleanMacs = new LinkedHashSet<>(Values.macList(body.get("macs")));
        userGroupMapper.deleteGroupDevices(id);
        for (String mac : cleanMacs) {
            deviceMapper.ensureDevice(mac);
            userGroupMapper.insertGroupDevice(id, mac);
        }
        auditService.record(admin, "GROUP_DEVICES_REPLACE", "", Map.of("groupId", id, "macs", new ArrayList<>(cleanMacs)), req);
        return Map.of("ok", true, "groupId", id, "macs", new ArrayList<>(cleanMacs));
    }

    // ---------------- 감사 로그 조회 ----------------
    /** 감사 로그({@code audit_log})를 사용자·MAC·액션·기간 필터와 페이지네이션으로 조회한다. */
    @GetMapping("/audit-logs")
    public Map<String, Object> listAuditLogs(
            @RequestParam(required = false) Long userId,
            @RequestParam(required = false) String mac,
            @RequestParam(required = false) String action,
            @RequestParam(required = false) String start,
            @RequestParam(required = false) String end,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "50") int size) {
        int safePage = Math.max(0, page);
        int safeSize = Math.max(1, Math.min(200, size));
        String normMac = (mac == null || mac.isBlank()) ? null : AccessControlService.normalizeMac(mac);
        String cleanAction = (action == null || action.isBlank()) ? null : action.trim();
        String cleanStart = (start == null || start.isBlank()) ? null : start.trim().replace("T", " ");
        String cleanEnd = (end == null || end.isBlank()) ? null : end.trim().replace("T", " ");

        long total = systemMapper.countAuditLogs(userId, normMac, cleanAction, cleanStart, cleanEnd);
        List<Map<String, Object>> rows = systemMapper.selectAuditLogs(
            userId, normMac, cleanAction, cleanStart, cleanEnd, safeSize, safePage * safeSize);
        for (Map<String, Object> r : rows) {
            Object d = r.get("detail");
            if (d instanceof String s) {
                try {
                    r.put("detail", objectMapper.readValue(s, Map.class));
                } catch (Exception ignored) {
                }
            }
        }
        return Map.of(
            "items", rows,
            "total", total,
            "page", safePage,
            "size", safeSize
        );
    }

    /** 사용자의 그룹 배정 목록을 기존 삭제 후 일괄 재삽입으로 교체한다. */
    private void replaceUserGroups(long userId, List<Long> groupIds) {
        userGroupMapper.deleteUserGroups(userId);
        for (Long gid : new LinkedHashSet<>(groupIds)) {
            userGroupMapper.insertUserGroup(userId, gid);
        }
    }

    /** {@code newParentId}부터 조상을 따라 올라가며 {@code groupId}가 나타나 순환 트리가 되는지 검사한다. */
    private boolean createsCycle(long groupId, long newParentId) {
        Long cur = newParentId;
        int guard = 0;
        while (cur != null && guard++ < 100) {
            if (cur == groupId) return true;
            cur = userGroupMapper.findGroupParentId(cur);
        }
        return false;
    }

    private static String str(Object v) {
        return v == null ? "" : String.valueOf(v).trim();
    }

    private static Long toNullableLong(Object v) {
        return Values.optLong(v, "parentId");
    }

    private static List<Long> toLongList(Object v) {
        return Values.longList(v, "groupIds");
    }
}
