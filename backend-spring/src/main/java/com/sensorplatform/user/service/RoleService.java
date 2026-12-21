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
 * <p>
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
        new PageDef("settings.plan", "settings", "설정", "평면도 배치 (관리자 전용)", true),
        new PageDef("settings.models", "settings", "설정", "진단모델 관리", false),
        new PageDef("settings.stat", "settings", "설정", "진동 통계 기준", false),
        new PageDef("settings.ultradb", "settings", "설정", "초음파 dB 보정", false),
        new PageDef("settings.mems", "settings", "설정", "MEMS 보정", false),
        new PageDef("settings.system", "settings", "설정", "수집 · 보관 (관리자 전용)", true),
        new PageDef("settings.csv", "settings", "설정", "CSV 가져오기 (관리자 전용)", true),
        new PageDef("settings.account", "settings", "설정", "내 계정 (비밀번호 변경)", false)
    );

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

    /** 역할 목록(배정 사용자 수, 허용 페이지 포함)과 권한 카탈로그. */
    RoleListResponse listRoles();

    /** 사용자 정의 역할을 검증·생성한다. */
    RoleSaveResponse createRole(RoleSaveRequest req);

    /**
     * 역할의 이름·설명·조작 권한·허용 페이지를 수정한다(본문에 있는 항목만).
     * 관리자 역할은 잠금 방지를 위해 항상 조작 권한과 전체 페이지를 유지한다.
     */
    RoleSaveResponse updateRole(String code, RoleSaveRequest req);

    /** 사용자 정의 역할을 삭제한다(기본 역할이거나 배정 사용자가 있으면 거절). 정규화된 코드를 돌려준다. */
    String deleteRole(String code);
}
