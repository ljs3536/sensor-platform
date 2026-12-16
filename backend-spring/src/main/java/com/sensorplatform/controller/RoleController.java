package com.sensorplatform.controller;

import com.sensorplatform.security.AppUserPrincipal;
import com.sensorplatform.service.AuditService;
import com.sensorplatform.service.RoleService;
import com.sensorplatform.support.Values;
import jakarta.servlet.http.HttpServletRequest;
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
 * 동적 역할({@code app_role}) 및 페이지/탭 권한 관리 REST API 컨트롤러({@code /api/admin/roles}).
 * <p>
 * {@code SecurityConfig}에 의해 {@code ROLE_ADMIN} 전용으로 보호되며,
 * 역할 생성·수정·삭제 시 {@link RoleService} 캐시를 즉시 갱신하고 {@code audit_log}에 기록한다.
 */
@RestController
@RequestMapping("/api/admin/roles")
public class RoleController {

    private final RoleService roleService;
    private final AuditService auditService;

    /**
     * 역할 관리 컨트롤러를 초기화한다.
     *
     * @param roleService  동적 역할·권한 카탈로그 서비스
     * @param auditService 감사 로그 기록 서비스
     */
    public RoleController(RoleService roleService, AuditService auditService) {
        this.roleService = roleService;
        this.auditService = auditService;
    }

    /** 전체 역할 목록과 화면·하위 탭 권한 카탈로그를 함께 조회한다. */
    @GetMapping
    public Map<String, Object> listRoles() {
        return Map.of(
            "items", roleService.listRoles(),
            "catalog", roleService.catalog()
        );
    }

    /** 신규 사용자 정의 역할을 생성하고 감사 로그를 남긴다. */
    @PostMapping
    public Map<String, Object> createRole(
            @AuthenticationPrincipal AppUserPrincipal admin,
            @RequestBody Map<String, Object> body,
            HttpServletRequest req) {
        boolean canOperate = Values.bool(body.get("canOperate"), false);
        Map<String, Object> created = roleService.createRole(
            Values.str(body.get("code")),
            Values.str(body.get("name")),
            Values.str(body.get("description")),
            canOperate,
            body.getOrDefault("allowedPages", java.util.List.of("site", "settings.account"))
        );
        auditService.record(admin, "ROLE_CREATE", "", created, req);
        return created;
    }

    /** 기존 역할의 표시 이름·설명·조작 권한·허용 페이지 목록을 수정한다. */
    @PatchMapping("/{code}")
    public Map<String, Object> updateRole(
            @AuthenticationPrincipal AppUserPrincipal admin,
            @PathVariable("code") String code,
            @RequestBody Map<String, Object> body,
            HttpServletRequest req) {
        String name = body.containsKey("name") ? Values.str(body.get("name")) : null;
        String desc = body.containsKey("description") ? Values.str(body.get("description")) : null;
        Boolean canOperate = body.containsKey("canOperate") ? Values.bool(body.get("canOperate"), false) : null;
        Object pages = body.containsKey("allowedPages") ? body.get("allowedPages") : null;
        Map<String, Object> updated = roleService.updateRole(code, name, desc, canOperate, pages);
        auditService.record(admin, "ROLE_UPDATE", "", updated, req);
        return updated;
    }

    /** 기본 시스템 역할이 아니고 배정된 사용자가 없는 사용자 정의 역할을 삭제한다. */
    @DeleteMapping("/{code}")
    public Map<String, Object> deleteRole(
            @AuthenticationPrincipal AppUserPrincipal admin,
            @PathVariable("code") String code,
            HttpServletRequest req) {
        String norm = Values.str(code).toUpperCase();
        roleService.deleteRole(norm);
        auditService.record(admin, "ROLE_DELETE", "", Map.of("code", norm), req);
        return Map.of("ok", true, "code", norm);
    }
}
