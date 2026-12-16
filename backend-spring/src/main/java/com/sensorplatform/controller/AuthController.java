package com.sensorplatform.controller;

import com.sensorplatform.config.AppProperties;
import com.sensorplatform.error.ApiException;
import com.sensorplatform.mapper.UserGroupMapper;
import com.sensorplatform.security.AppUserPrincipal;
import com.sensorplatform.service.AuditService;
import com.sensorplatform.service.RoleService;
import com.sensorplatform.service.SessionService;
import com.sensorplatform.support.Values;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 인증·세션·CSRF 토큰·비밀번호 변경 API 컨트롤러({@code /api/auth}).
 * <p>
 * {@code app_user} 테이블과 BCrypt 해시로 직접 로그인을 처리하며,
 * 타이밍 공격 방어(더미 BCrypt 비교), 연속 실패 계정 잠금, 세션 고정 방지, 다중 세션 정리를 수행한다.
 */
@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private final UserGroupMapper userGroupMapper;
    private final PasswordEncoder passwordEncoder;
    private final SecurityContextRepository securityContextRepository;
    private final AuditService auditService;
    private final AppProperties props;
    private final SessionService sessionService;
    private final RoleService roleService;

    /** 존재하지 않는 계정 로그인 시 비교용 BCrypt 해시(기동 시 무작위 값으로 생성, 같은 비용 계수). */
    private final String dummyHash;

    public AuthController(
            UserGroupMapper userGroupMapper,
            PasswordEncoder passwordEncoder,
            SecurityContextRepository securityContextRepository,
            AuditService auditService,
            AppProperties props,
            SessionService sessionService,
            RoleService roleService) {
        this.userGroupMapper = userGroupMapper;
        this.passwordEncoder = passwordEncoder;
        this.securityContextRepository = securityContextRepository;
        this.auditService = auditService;
        this.props = props;
        this.sessionService = sessionService;
        this.roleService = roleService;
        this.dummyHash = passwordEncoder.encode(java.util.UUID.randomUUID().toString());
    }

    /** 계정 잠금 시 반환할 안내 메시지를 설정 프로퍼티 기준으로 생성한다. */
    private String lockMessage() {
        return "로그인 " + props.getLockoutMaxFailures() + "회 연속 실패로 계정이 " + props.getLockoutMinutes() + "분간 잠겼습니다.";
    }

    /** SPA 클라이언트가 요청 헤더({@code X-XSRF-TOKEN})에 실을 CSRF 토큰 값을 반환한다. */
    @GetMapping("/csrf")
    public Map<String, Object> csrf(CsrfToken token) {
        return Map.of(
            "token", token != null ? token.getToken() : "",
            "headerName", token != null ? token.getHeaderName() : "X-XSRF-TOKEN"
        );
    }

    /**
     * 아이디·비밀번호를 검증해 세션을 발급하고 현재 사용자 프로필·권한 페이로드를 반환한다.
     * <p>
     * 비활성화·잠금·비밀번호 불일치 등 모든 인증 이벤트는 {@code audit_log}에 기록된다.
     */
    @PostMapping("/login")
    public Map<String, Object> login(
            @RequestBody Map<String, Object> body,
            HttpServletRequest req,
            HttpServletResponse res) {
        String username = body.get("username") == null ? "" : String.valueOf(body.get("username")).trim();
        String password = body.get("password") == null ? "" : String.valueOf(body.get("password"));
        if (username.isEmpty() || password.isEmpty()) {
            throw ApiException.badRequest("아이디와 비밀번호를 입력하세요.");
        }

        Map<String, Object> row = userGroupMapper.findUserByUsername(username);
        if (row == null) {
            // 없는 아이디도 BCrypt 비교 1회를 수행해 응답 시간으로 계정 존재 여부가 드러나지 않게 한다.
            passwordEncoder.matches(password, dummyHash);
            auditService.record(null, username, "LOGIN_FAILED", "", Map.of("reason", "unknown_user"), AuditService.extractIp(req));
            throw ApiException.unauthorized("INVALID_CREDENTIALS", "아이디 또는 비밀번호가 올바르지 않습니다.");
        }

        long userId = ((Number) row.get("id")).longValue();
        boolean enabled = Boolean.TRUE.equals(row.get("enabled")) || (row.get("enabled") instanceof Number n && n.intValue() != 0);
        if (!enabled) {
            auditService.record(userId, username, "LOGIN_FAILED", "", Map.of("reason", "disabled"), AuditService.extractIp(req));
            throw ApiException.unauthorized("ACCOUNT_DISABLED", "비활성화된 계정입니다. 관리자에게 문의하세요.");
        }

        Timestamp lockedUntil = toTimestamp(row.get("locked_until"));
        if (lockedUntil != null && lockedUntil.toInstant().isAfter(Instant.now())) {
            auditService.record(userId, username, "LOGIN_LOCKED", "", Map.of("lockedUntil", lockedUntil.toString()), AuditService.extractIp(req));
            throw ApiException.unauthorized("ACCOUNT_LOCKED", lockMessage());
        }
        // 잠금 기간이 지났으면 실패 횟수를 0부터 다시 센다(그대로 두면 잠금 해제 직후 1회 실패로 곧바로 다시 잠긴다).
        int prevFails = lockedUntil != null ? 0 : ((Number) row.get("failed_login_count")).intValue();

        String hash = String.valueOf(row.get("password_hash"));
        if (!passwordEncoder.matches(password, hash)) {
            int fails = prevFails + 1;
            if (fails >= props.getLockoutMaxFailures()) {
                Timestamp lockUntil = Timestamp.from(Instant.now().plus(props.getLockoutMinutes(), ChronoUnit.MINUTES));
                userGroupMapper.updateLoginLock(userId, fails, lockUntil);
                auditService.record(userId, username, "LOGIN_LOCKED", "", Map.of("failedCount", fails), AuditService.extractIp(req));
                throw ApiException.unauthorized("ACCOUNT_LOCKED", lockMessage());
            }
            userGroupMapper.updateLoginFailed(userId, fails);
            auditService.record(userId, username, "LOGIN_FAILED", "", Map.of("failedCount", fails), AuditService.extractIp(req));
            throw ApiException.unauthorized("INVALID_CREDENTIALS", "아이디 또는 비밀번호가 올바르지 않습니다.");
        }

        userGroupMapper.updateLoginSuccess(userId);

        AppUserPrincipal principal = new AppUserPrincipal(
            userId,
            String.valueOf(row.get("username")),
            String.valueOf(row.get("display_name")),
            String.valueOf(row.get("role")),
            true
        );

        // 세션 고정 공격 방지: 기존 세션 무효화 후 새 세션 발급
        HttpSession existing = req.getSession(false);
        if (existing != null) {
            existing.invalidate();
        }
        req.getSession(true);

        UsernamePasswordAuthenticationToken auth =
            new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities());
        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(auth);
        SecurityContextHolder.setContext(context);
        securityContextRepository.saveContext(context, req, res);

        auditService.record(principal, "LOGIN", "", Map.of("role", principal.getRole()), req);
        return buildMePayload(principal);
    }

    /** 현재 HTTP 세션을 무효화하고 {@code SecurityContext}를 비워 로그아웃 처리한다. */
    @PostMapping("/logout")
    public Map<String, Object> logout(
            @AuthenticationPrincipal AppUserPrincipal user,
            HttpServletRequest req) {
        auditService.record(user, "LOGOUT", "", Map.of(), req);
        HttpSession session = req.getSession(false);
        if (session != null) {
            session.invalidate();
        }
        SecurityContextHolder.clearContext();
        return Map.of("ok", true);
    }

    /** 현재 로그인한 사용자의 역할·허용 페이지·소속 그룹 정보를 반환한다. */
    @GetMapping("/me")
    public Map<String, Object> me(@AuthenticationPrincipal AppUserPrincipal user) {
        if (user == null) {
            throw ApiException.unauthorized("UNAUTHORIZED", "로그인이 필요합니다.");
        }
        return buildMePayload(user);
    }

    /** 현재 비밀번호를 확인한 뒤 새 비밀번호로 변경하고 다른 기기/브라우저의 세션을 모두 종료한다. */
    @PostMapping("/password")
    public Map<String, Object> changePassword(
            @AuthenticationPrincipal AppUserPrincipal user,
            @RequestBody Map<String, Object> body,
            HttpServletRequest req) {
        String current = body.get("currentPassword") == null ? "" : String.valueOf(body.get("currentPassword"));
        String next = body.get("newPassword") == null ? "" : String.valueOf(body.get("newPassword"));
        if (current.isEmpty()) {
            throw ApiException.badRequest("현재 비밀번호를 입력하세요.");
        }
        Values.checkPassword(next, "새 비밀번호");
        String hash = userGroupMapper.findPasswordHashById(user.getId());
        if (hash == null || !passwordEncoder.matches(current, hash)) {
            throw ApiException.badRequest("현재 비밀번호가 일치하지 않습니다.");
        }
        userGroupMapper.updatePasswordHash(user.getId(), passwordEncoder.encode(next));
        // 다른 브라우저·기기에 남은 세션은 종료(현재 세션은 유지)
        HttpSession currentSession = req.getSession(false);
        sessionService.invalidateOthers(user.getUsername(), currentSession == null ? null : currentSession.getId());
        auditService.record(user, "PASSWORD_CHANGE", "", Map.of(), req);
        return Map.of("ok", true);
    }

    /** 프론트엔드 전역 인증 상태에 필요한 사용자·역할·허용 페이지·소속 그룹 페이로드를 조합한다. */
    private Map<String, Object> buildMePayload(AppUserPrincipal user) {
        List<Map<String, Object>> groups = userGroupMapper.selectUserGroups(user.getId());
        RoleService.RoleInfo roleInfo = roleService.getRole(user.getRole());
        boolean isAdmin = roleInfo != null ? roleInfo.isAdmin() : user.isAdmin();
        boolean canOperate = roleInfo != null ? (roleInfo.isAdmin() || roleInfo.canOperate()) : user.isOperatorOrAdmin();
        List<String> allowedPages = roleInfo != null
            ? new java.util.ArrayList<>(roleInfo.allowedPages())
            : new java.util.ArrayList<>(RoleService.ALL_PAGE_KEYS);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", user.getId());
        out.put("username", user.getUsername());
        out.put("displayName", user.getDisplayName());
        out.put("role", user.getRole());
        out.put("roleName", roleInfo != null ? roleInfo.name() : user.getRole());
        out.put("isAdmin", isAdmin);
        out.put("canOperate", canOperate);
        out.put("allowedPages", allowedPages);
        out.put("groups", groups);
        out.put("allMacs", isAdmin);
        return out;
    }

    /** JDBC 결과의 {@code locked_until} 값을 {@link Timestamp}로 안전 변환한다. */
    private static Timestamp toTimestamp(Object val) {
        if (val instanceof Timestamp ts) return ts;
        if (val instanceof java.time.LocalDateTime ldt) return Timestamp.valueOf(ldt);
        return null;
    }
}
