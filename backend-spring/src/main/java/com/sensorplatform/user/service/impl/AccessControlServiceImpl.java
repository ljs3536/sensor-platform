package com.sensorplatform.user.service.impl;

import com.sensorplatform.common.error.ApiException;
import com.sensorplatform.common.security.AppUserPrincipal;
import com.sensorplatform.site.mapper.SiteMapper;
import com.sensorplatform.user.mapper.UserGroupMapper;
import com.sensorplatform.user.service.AccessControlService;
import com.sensorplatform.user.service.AdminScope;
import com.sensorplatform.user.vo.SensorGroupVO;
import com.sensorplatform.user.service.RoleService;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.springframework.stereotype.Service;

/** {@link AccessControlService} 구현. */
@Service("accessControlService")
public class AccessControlServiceImpl implements AccessControlService {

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
    public AccessControlServiceImpl(UserGroupMapper userGroupMapper, SiteMapper siteMapper, RoleService roleService) {
        this.userGroupMapper = userGroupMapper;
        this.siteMapper = siteMapper;
        this.roleService = roleService;
    }

    /** 관리자({@code ADMIN} 또는 {@code is_admin=1}) 권한을 강제한다(미충족 시 403). */
    @Override
    public void requireAdmin(AppUserPrincipal user) {
        if (user == null || !roleService.isAdmin(user)) {
            throw ApiException.forbidden("FORBIDDEN_ROLE", "관리자(ADMIN) 권한이 필요합니다.");
        }
    }

    /** 운영자 이상({@code is_admin=1} 또는 {@code can_operate=1}) 조작 권한을 강제한다(미충족 시 403). */
    @Override
    public void requireOperatorOrAdmin(AppUserPrincipal user) {
        if (user == null || !roleService.canOperate(user)) {
            throw ApiException.forbidden("FORBIDDEN_ROLE", "조작(운영자 이상) 권한이 필요합니다.");
        }
    }

    /**
     * 비관리자 사용자에게 계층형 그룹을 통해 허용된 MAC 주소 집합을 조회한다.
     *
     * {@code ADMIN}은 호출 측에서 {@code allMacs=true}로 전체 허용 처리하므로 빈 집합을 반환한다.
     *
     * @param user 인증 사용자
     * @return 허용된 MAC 집합(비관리자 기준)
     */
    @Override
    public Set<String> allowedMacs(AppUserPrincipal user) {
        if (user == null || user.isAdmin()) {
            return Collections.emptySet(); // ADMIN은 allMacs=true로 처리
        }
        // 재귀 CTE 쿼리로 배정 그룹 및 모든 하위 그룹의 센서 MAC을 조회한다.
        List<String> rows = userGroupMapper.selectAllowedMacsByUserId(user.getId());
        return new LinkedHashSet<>(rows);
    }

    /** 단일 MAC에 대한 접근 권한을 검증한다(비허용 시 403 {@code FORBIDDEN_MAC}). */
    @Override
    public void requireMacAccess(AppUserPrincipal user, String mac) {
        String norm = AccessControlService.normalizeMac(mac);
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
    @Override
    public void requireAllMacAccess(AppUserPrincipal user, Collection<String> macs) {
        if (macs == null || macs.isEmpty()) {
            throw ApiException.badRequest("대상 MAC 목록이 비어 있습니다.");
        }
        if (user.isAdmin()) {
            return;
        }
        Set<String> allowed = allowedMacs(user);
        for (String mac : macs) {
            String norm = AccessControlService.normalizeMac(mac);
            if (norm.isEmpty() || !allowed.contains(norm)) {
                throw ApiException.forbidden("FORBIDDEN_MAC", "권한이 없는 센서가 포함되어 요청이 거절되었습니다: " + norm);
            }
        }
    }

    /**
     * 평면도 이미지 접근 권한 검증. 비관리자는 소속 그룹(하위 포함)의 평면도와 할당 MAC이 배치된 평면도만,
     * 평면도 배치 권한이 있으면 전사 평면도도 볼 수 있다.
     */
    @Override
    public void requirePlanAccess(AppUserPrincipal user, long planId) {
        if (user.isAdmin()) {
            return;
        }
        int cnt = siteMapper.countPlanVisible(planId, adminScope(user).groupIds(), allowedMacs(user),
            roleService.hasAnyPage(user, "admin.plan"));
        if (cnt == 0) {
            throw ApiException.forbidden("FORBIDDEN_PLAN", "해당 평면도에 대한 접근 권한이 없습니다.");
        }
    }

    @Override
    public void requirePage(AppUserPrincipal user, String... keys) {
        if (user == null || !roleService.hasAnyPage(user, keys)) {
            throw ApiException.forbidden("FORBIDDEN_ROLE", "해당 화면 또는 기능에 대한 접근 권한이 없습니다.");
        }
    }

    @Override
    public AdminScope adminScope(AppUserPrincipal user) {
        if (user != null && user.isAdmin()) {
            return new AdminScope(true, Set.of(), Set.of());
        }
        if (user == null) {
            return new AdminScope(false, Set.of(), Set.of());
        }
        Set<Long> own = new LinkedHashSet<>();
        for (SensorGroupVO g : userGroupMapper.selectUserGroups(user.getId())) {
            own.add(g.getId());
        }
        Set<Long> subtree = new LinkedHashSet<>(userGroupMapper.selectGroupSubtreeIds(user.getId()));
        return new AdminScope(false, Collections.unmodifiableSet(subtree), Collections.unmodifiableSet(own));
    }
}
