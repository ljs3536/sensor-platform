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

/**
 * 계층형 센서 그룹({@code sensor_group.parent_id}) 기반 MAC 접근 권한 및 IDOR 차단 서비스(DDL 5.1 패턴).
 * <p>
 * 동적 역할({@link RoleService}) 기반의 관리자/운영자 권한 검사와 함께,
 * 비관리자 사용자가 자신에게 배정된 그룹(하위 그룹 포함) 밖의 센서 MAC이나 평면도에 접근하지 못하도록 차단한다.
 */
@Service
public class AccessControlService {

    private final UserGroupMapper userGroupMapper;
    private final SiteMapper siteMapper;
    private final RoleService roleService;

    /**
     * 접근 제어 서비스를 초기화한다.
     *
     * @param userGroupMapper 사용자-그룹 계층 허용 MAC 조회 매퍼
     * @param siteMapper      평면도 접근 권한 확인 매퍼
     * @param roleService     동적 역할 권한 판별 서비스
     */
    public AccessControlService(UserGroupMapper userGroupMapper, SiteMapper siteMapper, RoleService roleService) {
        this.userGroupMapper = userGroupMapper;
        this.siteMapper = siteMapper;
        this.roleService = roleService;
    }

    /** MAC 문자열을 앞뒤 공백 제거 후 대문자로 정규화한다. */
    public static String normalizeMac(String raw) {
        return raw == null ? "" : raw.trim().toUpperCase();
    }

    /** 관리자({@code ADMIN} 또는 {@code is_admin=1}) 권한을 강제한다(미충족 시 403). */
    public void requireAdmin(AppUserPrincipal user) {
        if (user == null || !roleService.isAdmin(user)) {
            throw ApiException.forbidden("FORBIDDEN_ROLE", "관리자(ADMIN) 권한이 필요합니다.");
        }
    }

    /** 운영자 이상({@code is_admin=1} 또는 {@code can_operate=1}) 조작 권한을 강제한다(미충족 시 403). */
    public void requireOperatorOrAdmin(AppUserPrincipal user) {
        if (user == null || !roleService.canOperate(user)) {
            throw ApiException.forbidden("FORBIDDEN_ROLE", "조작(운영자 이상) 권한이 필요합니다.");
        }
    }

    /**
     * 비관리자 사용자에게 계층형 그룹을 통해 허용된 MAC 주소 집합을 조회한다.
     * <p>
     * {@code ADMIN}은 호출 측에서 {@code allMacs=true}로 전체 허용 처리하므로 빈 집합을 반환한다.
     *
     * @param user 인증 사용자
     * @return 허용된 MAC 집합(비관리자 기준)
     */
    public Set<String> allowedMacs(AppUserPrincipal user) {
        if (user == null || user.isAdmin()) {
            return Collections.emptySet(); // ADMIN은 allMacs=true로 처리
        }
        // 재귀 CTE 쿼리로 배정 그룹 및 모든 하위 그룹의 센서 MAC을 조회한다.
        List<String> rows = userGroupMapper.selectAllowedMacsByUserId(user.getId());
        return new LinkedHashSet<>(rows);
    }

    /** 단일 MAC에 대한 접근 권한을 검증한다(비허용 시 403 {@code FORBIDDEN_MAC}). */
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
