package com.sensorplatform.common.security;

import com.sensorplatform.common.error.ApiException;
import com.sensorplatform.user.service.RoleService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * 역할의 허용 페이지/탭({@code app_role_page})을 백엔드 {@code /api/**} 경로에 강제하는 MVC 인터셉터.
 *
 * 프론트엔드 메뉴를 숨기는 것만으로 끝내지 않고, URL·API 직접 호출로 권한 없는 기능에 접근하려는 우회를
 * 컨트롤러 실행 전에 403({@code FORBIDDEN_ROLE})으로 차단한다.
 */
@Component
public class PagePermissionInterceptor implements HandlerInterceptor {

    private final RoleService roleService;

    /**
     * 페이지 권한 인터셉터를 초기화한다.
     *
     * @param roleService 역할별 허용 페이지·권한 조회 서비스
     */
    public PagePermissionInterceptor(RoleService roleService) {
        this.roleService = roleService;
    }

    /**
     * 요청 URI와 인증 사용자의 역할 허용 페이지 목록을 대조해 접근 가능 여부를 검증한다.
     *
     * @param req     HTTP 요청
     * @param res     HTTP 응답
     * @param handler 매핑된 핸들러
     * @return 접근 허용 시 {@code true} (거부 시 {@link ApiException} 발생)
     */
    @Override
    public boolean preHandle(HttpServletRequest req, HttpServletResponse res, Object handler) {
        String uri = req.getRequestURI();
        if (uri == null || !uri.startsWith("/api/")) return true;

        // 미인증 요청은 Spring Security 필터가 처리하므로 여기서는 통과시킨다.
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !(auth.getPrincipal() instanceof AppUserPrincipal user)) {
            return true;
        }
        // 관리자 역할(ADMIN 또는 is_admin=1)은 모든 페이지 API 접근을 허용한다.
        if (roleService.isAdmin(user)) {
            return true;
        }

        // API 경로 접두어별 필요 페이지/탭 키 매핑 검사 (구체 경로를 일반 경로보다 먼저 판별)
        if (uri.startsWith("/api/monitor")) {
            requireAny(user, "monitor");
        } else if (uri.equals("/api/analysis/ultrasonic-db")) {
            requireAny(user, "analysis", "settings.ultradb", "models.data", "models.infer");
        } else if (uri.equals("/api/analysis/mems-correction")) {
            requireAny(user, "analysis", "settings.mems");
        } else if (uri.equals("/api/analysis/defaults")) {
            requireAny(user, "analysis", "monitor", "settings.stat", "settings.mems", "settings.ultradb",
                "models.data", "models.infer");
        } else if (uri.equals("/api/analysis/vibration")) {
            // 진단모델 진동 AI 탭도 표본의 RAW·FFT 그래프를 그린다(이력·내보내기는 데이터 분석 전용).
            requireAny(user, "analysis", "models.data", "models.infer");
        } else if (uri.startsWith("/api/analysis")) {
            requireAny(user, "analysis");
        } else if (uri.startsWith("/api/models")) {
            requireAny(user, "models.data", "models.infer", "models.manage");
        } else if (uri.startsWith("/api/stats/exclusions")) {
            if ("GET".equalsIgnoreCase(req.getMethod())) {
                // 조회: 통계·분석(제외 배지)·장치 관리·진단모델(제외 숨기기) 화면에서 쓴다.
                requireAny(user, "stats.vibration", "stats.ultrasonic", "settings.stat", "analysis", "settings.devices",
                    "models.data", "models.infer");
            } else {
                // 등록·해제: 통계·분석·장치 관리 화면에서만 한다(조작 권한은 서비스에서 따로 검사).
                requireAny(user, "stats.vibration", "stats.ultrasonic", "analysis", "settings.devices");
            }
        } else if (uri.startsWith("/api/devices/") && uri.endsWith("/stats-reset")) {
            // 센서 이동 초기화는 설정 › 장치 관리 화면의 기능이다.
            requireAny(user, "settings.devices");
        } else if (uri.equals("/api/stats/status")) {
            // 재집계 상태: 통계 화면과, 재집계 중 저장을 막는 설정의 보정 탭들이 읽는다.
            requireAny(user, "stats.vibration", "stats.ultrasonic", "settings.stat", "settings.mems", "settings.ultradb");
        } else if (uri.startsWith("/api/stats/vibration/profiles")) {
            requireAny(user, "stats.vibration", "settings.stat");
        } else if (uri.startsWith("/api/stats/vibration")) {
            requireAny(user, "stats.vibration");
        } else if (uri.startsWith("/api/stats/ultrasonic")) {
            requireAny(user, "stats.ultrasonic");
        } else if (uri.startsWith("/api/stats")) {
            requireAny(user, "stats.vibration", "stats.ultrasonic", "settings.stat");
        } else if (uri.startsWith("/api/admin/roles")) {
            // 사용자 화면의 역할 선택도 역할 목록을 읽는다.
            if (isGet(req)) requireAny(user, "admin.roles", "admin.users");
            else requireAny(user, "admin.roles");
        } else if (uri.startsWith("/api/admin/users")) {
            requireAny(user, "admin.users");
        } else if (uri.equals("/api/admin/groups") && isGet(req)) {
            // 사용자 소속 그룹, 센서 등록 그룹, 평면도 관리 그룹 선택도 그룹 목록(범위 안)을 읽는다.
            requireAny(user, "admin.groups", "admin.users", "admin.plan", "settings.devices");
        } else if (uri.startsWith("/api/admin/groups")) {
            requireAny(user, "admin.groups");
        } else if (uri.startsWith("/api/admin/audit-logs")) {
            requireAny(user, "admin.audit");
        } else if (uri.startsWith("/api/admin/quarantine") || uri.startsWith("/api/settings")
                || uri.startsWith("/api/import")) {
            requireAny(user, "admin.data");
        } else if (uri.startsWith("/api/admin")) {
            // 위에서 매핑하지 않은 관리자 API는 관리자 역할만 쓴다.
            throw ApiException.forbidden("FORBIDDEN_ROLE", "관리자(ADMIN) 권한이 필요합니다.");
        } else if (uri.startsWith("/api/site/placements") || (uri.startsWith("/api/site/plans") && !isGet(req))) {
            requireAny(user, "admin.plan");
        } else if (uri.startsWith("/api/site/plans")) {
            requireAny(user, "site", "admin.plan");
        } else if (uri.startsWith("/api/site")) {
            requireAny(user, "site");
        }
        return true;
    }

    private static boolean isGet(HttpServletRequest req) {
        return "GET".equalsIgnoreCase(req.getMethod());
    }

    /**
     * 사용자가 지정된 페이지 키 중 하나 이상을 보유하지 않으면 403 예외를 발생시킨다.
     *
     * @param user 인증 사용자
     * @param keys 허용 페이지 키 후보(OR 조건)
     */
    private void requireAny(AppUserPrincipal user, String... keys) {
        if (!roleService.hasAnyPage(user, keys)) {
            throw ApiException.forbidden("FORBIDDEN_ROLE", "해당 화면 또는 기능에 대한 접근 권한이 없습니다.");
        }
    }
}
