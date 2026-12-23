package com.sensorplatform.user.controller;

import com.sensorplatform.common.dto.OkResponse;
import com.sensorplatform.common.security.AppUserPrincipal;
import com.sensorplatform.system.service.AuditService;
import com.sensorplatform.user.dto.RoleListResponse;
import com.sensorplatform.user.dto.RoleSaveRequest;
import com.sensorplatform.user.dto.RoleSaveResponse;
import com.sensorplatform.user.service.RoleService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 동적 역할 관리 API 컨트롤러({@code /api/admin/roles}, 관리자 전용).
 * 역할 생성·수정·삭제는 감사 로그에 남는다.
 */
@RestController
@RequestMapping("/api/admin/roles")
public class RoleController {

    private final RoleService roleService;
    private final AuditService auditService;

    public RoleController(RoleService roleService, AuditService auditService) {
        this.roleService = roleService;
        this.auditService = auditService;
    }

    /** 전체 역할 목록과 화면·하위 탭 권한 카탈로그를 함께 조회한다. */
    @GetMapping
    public RoleListResponse listRoles() {
        return roleService.listRoles();
    }

    /** 사용자 정의 역할을 생성한다. */
    @PostMapping
    public RoleSaveResponse createRole(@AuthenticationPrincipal AppUserPrincipal admin,
                                       @RequestBody RoleSaveRequest body, HttpServletRequest req) {
        RoleSaveResponse created = roleService.createRole(admin, body);
        auditService.record(admin, "ROLE_CREATE", "", auditDetail(created), req);
        return created;
    }

    /** 역할의 표시 이름·설명·조작 권한·허용 페이지 목록을 수정한다. */
    @PatchMapping("/{code}")
    public RoleSaveResponse updateRole(@AuthenticationPrincipal AppUserPrincipal admin, @PathVariable("code") String code,
                                       @RequestBody RoleSaveRequest body, HttpServletRequest req) {
        RoleSaveResponse updated = roleService.updateRole(admin, code, body);
        auditService.record(admin, "ROLE_UPDATE", "", auditDetail(updated), req);
        return updated;
    }

    /** 기본 역할이 아니고 배정 사용자가 없는 역할을 삭제한다. */
    @DeleteMapping("/{code}")
    public OkResponse deleteRole(@AuthenticationPrincipal AppUserPrincipal admin, @PathVariable("code") String code,
                                         HttpServletRequest req) {
        String norm = roleService.deleteRole(admin, code);
        auditService.record(admin, "ROLE_DELETE", "", Map.of("code", norm), req);
        return OkResponse.success().with("code", norm);
    }

    private static Map<String, Object> auditDetail(RoleSaveResponse r) {
        Map<String, Object> d = new LinkedHashMap<>();
        if (r.getOk() != null) d.put("ok", r.getOk());
        d.put("code", r.getCode());
        d.put("name", r.getName());
        d.put("description", r.getDescription());
        d.put("canOperate", r.getCanOperate());
        d.put("allowedPages", r.getAllowedPages());
        return d;
    }
}
