package com.sensorplatform.user.service;

import com.sensorplatform.common.security.AppUserPrincipal;
import java.util.Collection;
import java.util.Set;

/**
 * 계층형 센서 그룹({@code sensor_group.parent_id}) 기반 MAC 접근 권한 및 IDOR 차단 서비스(DDL 5.1 패턴).
 *
 * 동적 역할({@link RoleService}) 기반의 관리자/운영자 권한 검사와 함께,
 * 비관리자 사용자가 자신에게 배정된 그룹(하위 그룹 포함) 밖의 센서 MAC이나 평면도에 접근하지 못하도록 차단한다.
 */
public interface AccessControlService {


    /** MAC 문자열을 앞뒤 공백 제거 후 대문자로 정규화한다. */
    public static String normalizeMac(String raw) {
        return raw == null ? "" : raw.trim().toUpperCase();
    }


    /** 관리자({@code ADMIN} 또는 {@code is_admin=1}) 권한을 강제한다(미충족 시 403). */
    void requireAdmin(AppUserPrincipal user);


    /** 운영자 이상({@code is_admin=1} 또는 {@code can_operate=1}) 조작 권한을 강제한다(미충족 시 403). */
    void requireOperatorOrAdmin(AppUserPrincipal user);


    /**
     * 비관리자 사용자에게 계층형 그룹을 통해 허용된 MAC 주소 집합을 조회한다.
     *
     * {@code ADMIN}은 호출 측에서 {@code allMacs=true}로 전체 허용 처리하므로 빈 집합을 반환한다.
     *
     * @param user 인증 사용자
     * @return 허용된 MAC 집합(비관리자 기준)
     */
    Set<String> allowedMacs(AppUserPrincipal user);


    /** 단일 MAC에 대한 접근 권한을 검증한다(비허용 시 403 {@code FORBIDDEN_MAC}). */
    void requireMacAccess(AppUserPrincipal user, String mac);


    /** 다중 MAC 검증: 1대라도 비허용 MAC이 포함되면 전체 요청을 403 FORBIDDEN_MAC으로 거절한다. */
    void requireAllMacAccess(AppUserPrincipal user, Collection<String> macs);


    /**
     * 평면도 이미지 접근 권한 검증: 비관리자는 할당 MAC이 1개 이상 배치된 평면도만 접근 허용.
     * 평면도 배치 권한({@code admin.plan})이 있으면 모든 평면도 이미지를 볼 수 있다.
     */
    void requirePlanAccess(AppUserPrincipal user, long planId);

    /** 지정한 페이지/탭 권한 키 중 하나라도 없으면 403({@code FORBIDDEN_ROLE}). 관리자 역할은 통과한다. */
    void requirePage(AppUserPrincipal user, String... keys);

    /** 관리자 메뉴 작업의 그룹 범위(ADMIN은 전체, 그 밖은 소속 그룹과 하위 그룹). */
    AdminScope adminScope(AppUserPrincipal user);
}
