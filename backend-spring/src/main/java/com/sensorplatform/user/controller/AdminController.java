package com.sensorplatform.user.controller;

import com.sensorplatform.auth.dto.PasswordRequest;
import com.sensorplatform.common.dto.IdResponse;
import com.sensorplatform.common.dto.ItemsResponse;
import com.sensorplatform.common.dto.OkResponse;
import com.sensorplatform.common.security.AppUserPrincipal;
import com.sensorplatform.system.dto.AuditLogPageResponse;
import com.sensorplatform.system.service.AuditService;
import com.sensorplatform.system.vo.AuditLogSearchVO;
import com.sensorplatform.user.dto.GroupDevicesRequest;
import com.sensorplatform.user.dto.GroupDevicesResponse;
import com.sensorplatform.user.dto.GroupSaveRequest;
import com.sensorplatform.user.dto.UserCreateResponse;
import com.sensorplatform.user.dto.UserSaveRequest;
import com.sensorplatform.user.service.AccessControlService;
import com.sensorplatform.user.service.GroupAdminService;
import com.sensorplatform.user.service.UserAdminService;
import com.sensorplatform.user.vo.SensorGroupVO;
import com.sensorplatform.user.vo.UserVO;
import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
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
 * 관리자 메뉴의 사용자·계층형 센서 그룹·감사 로그 API 컨트롤러({@code /api/admin}).
 *
 * 탭 권한({@code admin.users}·{@code admin.groups}·{@code admin.audit})은 {@code PagePermissionInterceptor}가,
 * 그룹 범위와 권한 상승 방지는 각 서비스가 검사한다. 모든 변경을 {@code audit_log}에 기록한다.
 */
@RestController
@RequestMapping("/api/admin")
public class AdminController {

    private final UserAdminService userAdminService;
    private final GroupAdminService groupAdminService;
    private final AuditService auditService;
    private final AccessControlService access;

    public AdminController(UserAdminService userAdminService, GroupAdminService groupAdminService, AuditService auditService,
                           AccessControlService access) {
        this.userAdminService = userAdminService;
        this.groupAdminService = groupAdminService;
        this.auditService = auditService;
        this.access = access;
    }

    // ---------------- 사용자 관리 ----------------
    /** 사용자 목록(배정 그룹, 현재 잠금 여부 포함). ADMIN이 아니면 자신과 관리할 수 있는 사용자만. */
    @GetMapping("/users")
    public ItemsResponse<UserVO> listUsers(@AuthenticationPrincipal AppUserPrincipal admin) {
        return ItemsResponse.of(userAdminService.listUsers(admin));
    }

    /** 사용자를 등록하고 초기 센서 그룹을 배정한다. */
    @PostMapping("/users")
    public UserCreateResponse createUser(@AuthenticationPrincipal AppUserPrincipal admin,
                                         @RequestBody UserSaveRequest body, HttpServletRequest req) {
        UserCreateResponse created = userAdminService.createUser(admin, body);
        auditService.record(admin, "USER_CREATE", "", Map.of("userId", created.getId(), "username", created.getUsername(),
            "role", created.getRole(), "groupIds", created.getGroupIds()), req);
        return created;
    }

    /** 사용자 정보(표시 이름·역할·활성 여부·잠금 해제·배정 그룹)를 수정한다. */
    @PatchMapping("/users/{id}")
    public OkResponse updateUser(@AuthenticationPrincipal AppUserPrincipal admin, @PathVariable("id") long id,
                                         @RequestBody UserSaveRequest body, HttpServletRequest req) {
        boolean sessionsInvalidated = userAdminService.updateUser(admin, id, body, AuditService.extractIp(req));
        return OkResponse.success().with("id", id).with("sessionsInvalidated", sessionsInvalidated);
    }

    /** 비밀번호를 초기화하고 잠금 해제 및 기존 세션을 모두 끝낸다. */
    @PostMapping("/users/{id}/reset-password")
    public IdResponse resetPassword(@AuthenticationPrincipal AppUserPrincipal admin, @PathVariable("id") long id,
                                    @RequestBody PasswordRequest body, HttpServletRequest req) {
        userAdminService.resetPassword(admin, id, body.getNewPassword());
        auditService.record(admin, "USER_RESET_PASSWORD", "", Map.of("userId", id), req);
        return new IdResponse(id);
    }

    // ---------------- 계층형 센서 그룹 관리 ----------------
    /** 센서 그룹 목록(장치 수·사용자 수 포함). ADMIN이 아니면 소속 그룹과 하위 그룹만. */
    @GetMapping("/groups")
    public ItemsResponse<SensorGroupVO> listGroups(@AuthenticationPrincipal AppUserPrincipal admin) {
        return ItemsResponse.of(groupAdminService.listGroups(admin));
    }

    /** 센서 그룹을 생성한다(상위 그룹 지정 가능). 응답: id·parentId·name·description */
    @PostMapping("/groups")
    public SensorGroupVO createGroup(@AuthenticationPrincipal AppUserPrincipal admin,
                                           @RequestBody GroupSaveRequest body, HttpServletRequest req) {
        SensorGroupVO g = groupAdminService.createGroup(admin, body);
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("groupId", g.getId());
        detail.put("name", g.getName());
        detail.put("parentId", g.getParentId());
        auditService.record(admin, "GROUP_CREATE", "", detail, req);
        return g;
    }

    /** 센서 그룹의 이름·설명·상위 그룹을 수정한다. */
    @PatchMapping("/groups/{id}")
    public IdResponse updateGroup(@AuthenticationPrincipal AppUserPrincipal admin, @PathVariable("id") long id,
                                  @RequestBody GroupSaveRequest body, HttpServletRequest req) {
        groupAdminService.updateGroup(admin, id, body);
        auditService.record(admin, "GROUP_UPDATE", "", Map.of("groupId", id), req);
        return new IdResponse(id);
    }

    /** 센서 그룹을 삭제한다. */
    @DeleteMapping("/groups/{id}")
    public IdResponse deleteGroup(@AuthenticationPrincipal AppUserPrincipal admin, @PathVariable("id") long id,
                                  HttpServletRequest req) {
        groupAdminService.deleteGroup(admin, id);
        auditService.record(admin, "GROUP_DELETE", "", Map.of("groupId", id), req);
        return new IdResponse(id);
    }

    /** 그룹에 배정된 MAC과 어느 그룹에도 없는 MAC. */
    @GetMapping("/groups/{id}/devices")
    public GroupDevicesResponse getGroupDevices(@AuthenticationPrincipal AppUserPrincipal admin, @PathVariable("id") long id) {
        return groupAdminService.groupDevices(admin, id);
    }

    /** 그룹 배정 MAC을 전체 교체한다(미등록 MAC은 장치로 자동 등록). */
    @PutMapping("/groups/{id}/devices")
    public OkResponse replaceGroupDevices(@AuthenticationPrincipal AppUserPrincipal admin,
                                                           @PathVariable("id") long id,
                                                           @RequestBody GroupDevicesRequest body, HttpServletRequest req) {
        List<String> macs = groupAdminService.replaceGroupDevices(admin, id, body.getMacs());
        auditService.record(admin, "GROUP_DEVICES_REPLACE", "", Map.of("groupId", id, "macs", macs), req);
        return OkResponse.success().with("groupId", id).with("macs", macs);
    }

    // ---------------- 감사 로그 조회 ----------------
    /**
     * 감사 로그를 사용자·MAC·액션·기간 필터와 페이지(0부터)로 조회한다.
     * ADMIN이 아니면 자신·관리할 수 있는 사용자의 기록과, 볼 수 있는 센서가 대상인 기록만 보인다.
     */
    @GetMapping("/audit-logs")
    public AuditLogPageResponse listAuditLogs(
            @AuthenticationPrincipal AppUserPrincipal admin,
            @RequestParam(required = false) Long userId,
            @RequestParam(required = false) String mac,
            @RequestParam(required = false) String action,
            @RequestParam(required = false) String start,
            @RequestParam(required = false) String end,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "50") int size) {
        int safePage = Math.max(0, page);
        int safeSize = Math.max(1, Math.min(200, size));
        AuditLogSearchVO search = new AuditLogSearchVO();
        search.setUserId(userId);
        search.setMac(mac == null || mac.isBlank() ? null : AccessControlService.normalizeMac(mac));
        search.setAction(action == null || action.isBlank() ? null : action.trim());
        search.setStart(start == null || start.isBlank() ? null : start.trim().replace("T", " "));
        search.setEnd(end == null || end.isBlank() ? null : end.trim().replace("T", " "));
        search.setLimit(safeSize);
        search.setOffset(safePage * safeSize);
        if (!access.adminScope(admin).all()) {
            search.setScoped(true);
            search.setScopeUserIds(userAdminService.listUsers(admin).stream().map(UserVO::getId).toList());
            search.setScopeMacs(new ArrayList<>(access.allowedMacs(admin)));
        }
        return auditService.listAuditLogs(search, safePage);
    }
}
