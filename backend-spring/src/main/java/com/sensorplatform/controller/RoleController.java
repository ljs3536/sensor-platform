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

/** 동적 역할 · 페이지/탭 권한 관리 API (/api/admin/roles, ADMIN 전용). */
@RestController
@RequestMapping("/api/admin/roles")
public class RoleController {

    private final RoleService roleService;
    private final AuditService auditService;

    public RoleController(RoleService roleService, AuditService auditService) {
        this.roleService = roleService;
        this.auditService = auditService;
    }

    @GetMapping
    public Map<String, Object> listRoles() {
        return Map.of(
            "items", roleService.listRoles(),
            "catalog", roleService.catalog()
        );
    }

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
