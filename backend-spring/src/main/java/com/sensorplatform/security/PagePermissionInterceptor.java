package com.sensorplatform.security;

import com.sensorplatform.error.ApiException;
import com.sensorplatform.service.RoleService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * 역할의 허용 페이지/탭(app_role.allowed_pages)을 백엔드 API 경로에도 강제한다.
 * 화면 메뉴만 숨겨도 URL/API 직접 호출로 우회되지 않도록 차단한다.
 */
@Component
public class PagePermissionInterceptor implements HandlerInterceptor {

    private final RoleService roleService;

    public PagePermissionInterceptor(RoleService roleService) {
        this.roleService = roleService;
    }

    @Override
    public boolean preHandle(HttpServletRequest req, HttpServletResponse res, Object handler) {
        String uri = req.getRequestURI();
        if (uri == null || !uri.startsWith("/api/")) return true;

        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !(auth.getPrincipal() instanceof AppUserPrincipal user)) {
            return true;
        }
        if (roleService.isAdmin(user)) {
            return true;
        }

        if (uri.startsWith("/api/monitor")) {
            requireAny(user, "monitor");
        } else if (uri.equals("/api/analysis/ultrasonic-db")) {
            requireAny(user, "analysis", "settings.ultradb", "models.data", "models.infer");
        } else if (uri.equals("/api/analysis/mems-correction")) {
            requireAny(user, "analysis", "settings.mems");
        } else if (uri.equals("/api/analysis/defaults")) {
            requireAny(user, "analysis", "settings.stat", "settings.mems", "settings.ultradb");
        } else if (uri.startsWith("/api/analysis")) {
            requireAny(user, "analysis");
        } else if (uri.startsWith("/api/models")) {
            requireAny(user, "models.data", "models.infer", "models.manage", "settings.models");
        } else if (uri.startsWith("/api/stats/vibration/profiles")) {
            requireAny(user, "stats.vibration", "settings.stat");
        } else if (uri.startsWith("/api/stats/vibration")) {
            requireAny(user, "stats.vibration");
        } else if (uri.startsWith("/api/stats/ultrasonic")) {
            requireAny(user, "stats.ultrasonic");
        } else if (uri.startsWith("/api/stats")) {
            requireAny(user, "stats.vibration", "stats.ultrasonic", "settings.stat");
        } else if (uri.startsWith("/api/site")) {
            requireAny(user, "site", "settings.plan");
        }
        return true;
    }

    private void requireAny(AppUserPrincipal user, String... keys) {
        if (!roleService.hasAnyPage(user, keys)) {
            throw ApiException.forbidden("FORBIDDEN_ROLE", "해당 화면 또는 기능에 대한 접근 권한이 없습니다.");
        }
    }
}
