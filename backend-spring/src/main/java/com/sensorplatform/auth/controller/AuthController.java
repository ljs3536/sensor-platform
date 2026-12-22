package com.sensorplatform.auth.controller;

import com.sensorplatform.auth.dto.CsrfResponse;
import com.sensorplatform.auth.dto.LoginRequest;
import com.sensorplatform.auth.dto.MeResponse;
import com.sensorplatform.auth.dto.PasswordRequest;
import com.sensorplatform.auth.service.AuthService;
import com.sensorplatform.common.dto.OkResponse;
import com.sensorplatform.common.error.ApiException;
import com.sensorplatform.common.security.AppUserPrincipal;
import com.sensorplatform.system.service.AuditService;
import com.sensorplatform.user.event.AccessChangedEvent;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.util.Map;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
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
 * 자격 검증(타이밍 공격 방어, 연속 실패 잠금)은 {@link AuthService}가 맡고,
 * 이 컨트롤러는 세션 고정 방지(재발급)와 SecurityContext 저장·정리를 맡는다.
 */
@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private final AuthService authService;
    private final SecurityContextRepository securityContextRepository;
    private final AuditService auditService;
    private final ApplicationEventPublisher events;

    public AuthController(AuthService authService, SecurityContextRepository securityContextRepository, AuditService auditService,
                          ApplicationEventPublisher events) {
        this.authService = authService;
        this.securityContextRepository = securityContextRepository;
        this.auditService = auditService;
        this.events = events;
    }

    /** SPA 클라이언트가 요청 헤더({@code X-XSRF-TOKEN})에 실을 CSRF 토큰 값을 반환한다. */
    @GetMapping("/csrf")
    public CsrfResponse csrf(CsrfToken token) {
        CsrfResponse out = new CsrfResponse();
        out.setToken(token != null ? token.getToken() : "");
        out.setHeaderName(token != null ? token.getHeaderName() : "X-XSRF-TOKEN");
        return out;
    }

    /** 아이디·비밀번호를 검증해 세션을 발급하고 현재 사용자 정보를 반환한다. */
    @PostMapping("/login")
    public MeResponse login(@RequestBody LoginRequest body, HttpServletRequest req, HttpServletResponse res) {
        AppUserPrincipal principal = authService.authenticate(body.getUsername(), body.getPassword(), AuditService.extractIp(req));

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
        return authService.me(principal);
    }

    /**
     * 현재 HTTP 세션을 무효화하고 {@code SecurityContext}를 비워 로그아웃 처리한다.
     * 이 세션으로 열려 있던 수신 모니터 WebSocket이 60초 주기 확인을 기다리지 않고 바로(4401) 닫히도록
     * 세션을 지운 뒤 해당 사용자의 실시간 세션 재확인을 요청한다(같은 사용자의 다른 로그인 세션은 그대로 유지).
     */
    @PostMapping("/logout")
    public OkResponse logout(@AuthenticationPrincipal AppUserPrincipal user, HttpServletRequest req) {
        auditService.record(user, "LOGOUT", "", Map.of(), req);
        HttpSession session = req.getSession(false);
        if (session != null) {
            session.invalidate();
        }
        SecurityContextHolder.clearContext();
        if (user != null) {
            events.publishEvent(AccessChangedEvent.ofUser(user.getUsername()));
        }
        return OkResponse.success();
    }

    /** 현재 로그인한 사용자의 역할·허용 페이지·소속 그룹 정보를 반환한다. */
    @GetMapping("/me")
    public MeResponse me(@AuthenticationPrincipal AppUserPrincipal user) {
        if (user == null) {
            throw ApiException.unauthorized("UNAUTHORIZED", "로그인이 필요합니다.");
        }
        return authService.me(user);
    }

    /** 현재 비밀번호를 확인한 뒤 새 비밀번호로 바꾸고 다른 기기/브라우저의 세션을 모두 끝낸다. */
    @PostMapping("/password")
    public OkResponse changePassword(@AuthenticationPrincipal AppUserPrincipal user,
                                     @RequestBody PasswordRequest body, HttpServletRequest req) {
        HttpSession current = req.getSession(false);
        authService.changePassword(user, body.getCurrentPassword(), body.getNewPassword(), current == null ? "" : current.getId());
        auditService.record(user, "PASSWORD_CHANGE", "", Map.of(), req);
        return OkResponse.success();
    }
}
