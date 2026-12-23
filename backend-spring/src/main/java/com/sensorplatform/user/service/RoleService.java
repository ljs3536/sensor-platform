package com.sensorplatform.user.service;

import com.sensorplatform.common.security.AppUserPrincipal;
import com.sensorplatform.user.dto.RoleListResponse;
import com.sensorplatform.user.dto.RoleSaveRequest;
import com.sensorplatform.user.dto.RoleSaveResponse;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 동적 역할({@code app_role}) 및 화면 메뉴·하위 탭별 접근 권한을 관리하는 RBAC 서비스.
 *
 * 역할 정보는 메모리에 캐싱해 매 요청 권한 검사의 DB 부하를 줄이고, 역할 생성·수정·삭제 시 캐시를 즉시 비운다.
 */
public interface RoleService {

    /** 프론트엔드 화면/하위 탭 권한 카탈로그 항목 정의. */
    record PageDef(String key, String group, String groupLabel, String label, boolean adminOnly) {}

    /** 플랫폼 전체에서 제어 가능한 화면·하위 탭 권한 마스터 카탈로그. */
    List<PageDef> PAGE_CATALOG = List.of(
        new PageDef("site", "site", "센서 현황", "센서 현황 (평면도 · 목록 · 알림)", false),
        new PageDef("monitor", "monitor", "센서 수신 모니터", "센서 수신 모니터", false),
        new PageDef("analysis", "analysis", "데이터 분석", "데이터 분석 (진동 · 초음파)", false),
        new PageDef("models.data", "models", "진단모델", "데이터 확인 · 학습", false),
        new PageDef("models.infer", "models", "진단모델", "추론 테스트 · 이력", false),
        new PageDef("models.manage", "models", "진단모델", "모델 관리", false),
        new PageDef("stats.vibration", "stats", "통계", "진동 SRSS (ISO 20816-3)", false),
        new PageDef("stats.ultrasonic", "stats", "통계", "초음파 dB · ΔdB", false),
        new PageDef("settings.devices", "settings", "설정", "장치 관리", false),
        new PageDef("settings.stat", "settings", "설정", "진동 통계 기준", false),
        new PageDef("settings.ultradb", "settings", "설정", "초음파 dB 보정", false),
        new PageDef("settings.mems", "settings", "설정", "MEMS 보정", false),
        new PageDef("admin.users", "admin", "관리자", "사용자", false),
        new PageDef("admin.groups", "admin", "관리자", "센서 그룹", false),
        new PageDef("admin.roles", "admin", "관리자", "역할 · 페이지 권한", false),
        new PageDef("admin.audit", "admin", "관리자", "감사 로그", false),
        new PageDef("admin.data", "admin", "관리자", "데이터 관리 (보관 기간 · CSV · 격리 파일)", false),
        new PageDef("admin.plan", "admin", "관리자", "평면도 배치", false)
    );

    /** 관리자 메뉴 탭 권한 키. 하나라도 있으면 관리자 메뉴가 보인다. */
    List<String> ADMIN_MENU_KEYS = List.of(
        "admin.users", "admin.groups", "admin.roles", "admin.audit", "admin.data", "admin.plan");

    /** 카탈로그의 전체 권한 키(순서 유지). */
    Set<String> ALL_PAGE_KEYS = Collections.unmodifiableSet(
        new LinkedHashSet<>(PAGE_CATALOG.stream().map(PageDef::key).toList()));

    /** DB에서 읽어 캐싱하는 역할 메타데이터 및 허용 페이지 집합(불변). */
    record RoleInfo(
            String code,
            String name,
            String description,
            boolean isSystem,
            boolean isAdmin,
            boolean canOperate,
            Set<String> allowedPages) {}

    /** 역할 캐시를 비운다. */
    void evictCache();

    /** 역할 코드의 {@link RoleInfo}(캐시 우선, 없으면 DB). 없는 역할이면 {@code null}. */
    RoleInfo getRole(String code);

    /** 역할 코드가 존재하는지 */
    boolean roleExists(String code);

    /** 관리자 역할({@code is_admin=1})인지(역할을 못 읽으면 코드 {@code ADMIN}로 판단). */
    boolean isAdmin(AppUserPrincipal user);

    /** 조작 권한({@code is_admin=1} 또는 {@code can_operate=1})이 있는지 */
    boolean canOperate(AppUserPrincipal user);

    /** 지정한 페이지/탭 권한 키 중 하나라도 허용되는지 */
    boolean hasAnyPage(AppUserPrincipal user, String... keys);

    /**
     * 역할이 요청자 역할의 범위 안인지 확인한다.
     * 관리자 역할이 아니고, 허용 페이지가 요청자의 부분집합이며, 조작 허용은 요청자도 가진 경우만 범위 안이다.
     * 요청자가 관리자 역할이면 항상 범위 안이다. 사용자에게 줄 수 있는 역할, 수정할 수 있는 사용자를 가르는 기준이다.
     */
    boolean roleWithin(String code, AppUserPrincipal user);

    /** 역할 목록(배정 사용자 수, 허용 페이지 포함)과 권한 카탈로그. */
    RoleListResponse listRoles();

    /** 사용자 정의 역할을 검증·생성한다. 관리자가 아닌 요청자는 자기 권한 안에서만 만들 수 있다. */
    RoleSaveResponse createRole(AppUserPrincipal actor, RoleSaveRequest req);

    /**
     * 역할의 이름·설명·조작 권한·허용 페이지를 수정한다(본문에 있는 항목만).
     * 관리자 역할은 잠금 방지를 위해 항상 조작 권한과 전체 페이지를 유지한다.
     * 관리자가 아닌 요청자는 기본 역할·자기 역할·자기보다 큰 역할을 고칠 수 없고, 자기 권한 밖으로 넓힐 수 없다.
     */
    RoleSaveResponse updateRole(AppUserPrincipal actor, String code, RoleSaveRequest req);

    /**
     * 사용자 정의 역할을 삭제한다(기본 역할이거나 배정 사용자가 있으면 거절). 정규화된 코드를 돌려준다.
     * 관리자가 아닌 요청자는 자기 역할·자기보다 큰 역할을 지울 수 없다.
     */
    String deleteRole(AppUserPrincipal actor, String code);
}
