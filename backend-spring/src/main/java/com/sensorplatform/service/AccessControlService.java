package com.sensorplatform.service;

import com.sensorplatform.error.ApiException;
import com.sensorplatform.mapper.SiteMapper;
import com.sensorplatform.mapper.UserGroupMapper;
import com.sensorplatform.security.AppUserPrincipal;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.springframework.stereotype.Service;

/** 계층형 센서 그룹(sensor_group.parent_id) 기반 MAC 권한 및 IDOR 차단 서비스 (DDL 5.1 패턴). */
@Service
public class AccessControlService {

    private final UserGroupMapper userGroupMapper;
    private final SiteMapper siteMapper;
    private final RoleService roleService;

    public AccessControlService(UserGroupMapper userGroupMapper, SiteMapper siteMapper, RoleService roleService) {
        this.userGroupMapper = userGroupMapper;
        this.siteMapper = siteMapper;
        this.roleService = roleService;
    }

    public static String normalizeMac(String raw) {
        return raw == null ? "" : raw.trim().toUpperCase();
    }

    public void requireAdmin(AppUserPrincipal user) {
        if (user == null || !roleService.isAdmin(user)) {
            throw ApiException.forbidden("FORBIDDEN_ROLE", "관리자(ADMIN) 권한이 필요합니다.");
        }
    }

    public void requireOperatorOrAdmin(AppUserPrincipal user) {
        if (user == null || !roleService.canOperate(user)) {
            throw ApiException.forbidden("FORBIDDEN_ROLE", "조작(운영자 이상) 권한이 필요합니다.");
        }
    }

    public Set<String> allowedMacs(AppUserPrincipal user) {
        if (user == null || user.isAdmin()) {
            return Collections.emptySet(); // ADMIN은 allMacs=true로 처리
        }
        List<String> rows = userGroupMapper.selectAllowedMacsByUserId(user.getId());
        return new LinkedHashSet<>(rows);
    }

    public void requireMacAccess(AppUserPrincipal user, String mac) {
        String norm = normalizeMac(mac);
        if (norm.isEmpty()) {
            throw ApiException.badRequest("MAC 주소가 필요합니다.");
        }
        if (user.isAdmin()) {
            return;
        }
        Set<String> allowed = allowedMacs(user);
        if (!allowed.contains(norm)) {
            throw ApiException.forbidden("FORBIDDEN_MAC", "해당 센서에 대한 접근 권한이 없습니다.");
        }
    }

    /** 다중 MAC 검증: 1대라도 비허용 MAC이 포함되면 전체 요청을 403 FORBIDDEN_MAC으로 거절한다. */
    public void requireAllMacAccess(AppUserPrincipal user, Collection<String> macs) {
        if (macs == null || macs.isEmpty()) {
            throw ApiException.badRequest("대상 MAC 목록이 비어 있습니다.");
        }
        if (user.isAdmin()) {
            return;
        }
        Set<String> allowed = allowedMacs(user);
        for (String mac : macs) {
            String norm = normalizeMac(mac);
            if (norm.isEmpty() || !allowed.contains(norm)) {
                throw ApiException.forbidden("FORBIDDEN_MAC", "권한이 없는 센서가 포함되어 요청이 거절되었습니다: " + norm);
            }
        }
    }

    /** 평면도 이미지 접근 권한 검증: 비관리자는 할당 MAC이 1개 이상 배치된 평면도만 접근 허용. */
    public void requirePlanAccess(AppUserPrincipal user, long planId) {
        if (user.isAdmin()) {
            return;
        }
        Set<String> allowed = allowedMacs(user);
        if (allowed.isEmpty()) {
            throw ApiException.forbidden("FORBIDDEN_PLAN", "해당 평면도에 대한 접근 권한이 없습니다.");
        }
        int cnt = siteMapper.countPlanAccess(planId, allowed);
        if (cnt == 0) {
            throw ApiException.forbidden("FORBIDDEN_PLAN", "해당 평면도에 대한 접근 권한이 없습니다.");
        }
    }
}
