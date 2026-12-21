package com.sensorplatform.common.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sensorplatform.common.error.GlobalExceptionHandler;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.www.BasicAuthenticationFilter;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.security.web.csrf.CsrfTokenRequestAttributeHandler;
import org.springframework.security.web.csrf.InvalidCsrfTokenException;
import org.springframework.security.web.csrf.MissingCsrfTokenException;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Spring Security 6 웹 보안 설정 클래스.
 * <p>
 * - 세션 기반 인증({@link HttpSessionSecurityContextRepository})과 BCrypt 비밀번호 해싱을 사용한다.
 * - SPA 환경에 맞춰 {@code XSRF-TOKEN} 쿠키와 {@code X-XSRF-TOKEN} 헤더 기반 CSRF 보호를 적용한다.
 * - 인증 실패(401) 및 권한·CSRF 거부(403)를 모두 RFC 7807 {@link ProblemDetail} JSON으로 응답한다.
 */
@Configuration
@EnableWebSecurity
public class SecurityConfig {

    private final ObjectMapper objectMapper;

    /**
     * 보안 설정을 초기화한다.
     *
     * @param objectMapper 보안 오류 {@link ProblemDetail} 직렬화용 매퍼
     */
    public SecurityConfig(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    /** 비밀번호 해싱 및 검증용 BCrypt 인코더 빈을 등록한다. */
    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    /** 인증 주체를 HTTP 세션(Spring Session JDBC)에 저장·복원하는 저장소 빈을 등록한다. */
    @Bean
    public SecurityContextRepository securityContextRepository() {
        return new HttpSessionSecurityContextRepository();
    }

    /**
     * HTTP 보안 필터 체인(CSRF, 세션 정책, URL 인가 규칙, 예외 응답 핸들러)을 구성한다.
     *
     * @param http {@link HttpSecurity} 빌더
     * @return 구성된 {@link SecurityFilterChain}
     * @throws Exception 보안 설정 구성 오류 시
     */
    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
        CookieCsrfTokenRepository csrfRepo = CookieCsrfTokenRepository.withHttpOnlyFalse();
        csrfRepo.setCookiePath("/");
        // Spring Security 6 SPA 호환: 쿠키 XSRF-TOKEN 값을 X-XSRF-TOKEN 헤더로 그대로 검증
        CsrfTokenRequestAttributeHandler csrfHandler = new CsrfTokenRequestAttributeHandler();
        csrfHandler.setCsrfRequestAttributeName(null);

        http
            .securityContext(sc -> sc.securityContextRepository(securityContextRepository()))
            .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.IF_REQUIRED))
            .csrf(csrf -> csrf
                .csrfTokenRepository(csrfRepo)
                .csrfTokenRequestHandler(csrfHandler)
                // 최초 로그인 요청은 아직 세션/CSRF 쿠키가 없을 수 있으므로 예외 처리
                .ignoringRequestMatchers("/api/auth/login")
                // 내부 서비스 간 호출(ingestor → Spring 실시간 이벤트)은 브라우저 요청이 아니다. X-Internal-Token으로 보호.
                .ignoringRequestMatchers("/internal/**")
            )
            .addFilterAfter(new CsrfCookieFilter(), BasicAuthenticationFilter.class)
            .authorizeHttpRequests(auth -> auth
                // 헬스 프로브·CSRF 토큰 발급·로그인은 비인증 접근 허용
                .requestMatchers(HttpMethod.GET, "/api/health/live", "/api/health/ready", "/api/auth/csrf").permitAll()
                .requestMatchers(HttpMethod.POST, "/api/auth/login").permitAll()
                // 관리자 전용 경로는 ROLE_ADMIN 필수
                .requestMatchers("/api/admin/**", "/api/settings/**", "/api/import/**").hasRole("ADMIN")
                // 나머지 모든 API는 인증 필수, 정적 SPA 경로는 permitAll
                .requestMatchers("/api/**").authenticated()
                .anyRequest().permitAll()
            )
            .exceptionHandling(ex -> ex
                .authenticationEntryPoint((req, res, authEx) ->
                    writeProblem(res, HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "로그인이 필요합니다.", req.getRequestURI())
                )
                .accessDeniedHandler((req, res, deniedEx) -> {
                    // CSRF 토큰 누락·불일치와 일반 역할 권한 부족을 구분된 오류 코드로 반환한다.
                    boolean csrfErr = deniedEx instanceof InvalidCsrfTokenException || deniedEx instanceof MissingCsrfTokenException;
                    String code = csrfErr ? "CSRF_INVALID" : "FORBIDDEN_ROLE";
                    String msg = csrfErr ? "유효한 X-XSRF-TOKEN 헤더가 필요합니다." : "접근 권한이 없습니다.";
                    writeProblem(res, HttpStatus.FORBIDDEN, code, msg, req.getRequestURI());
                })
            )
            // 커스텀 REST 로그인(/api/auth/login)을 사용하므로 기본 폼/Basic/로그아웃 비활성화
            .httpBasic(b -> b.disable())
            .formLogin(f -> f.disable())
            .logout(l -> l.disable());

        return http.build();
    }

    /**
     * 필터 레벨 보안 예외를 RFC 7807 {@code application/problem+json} 응답으로 직접 기록한다.
     *
     * @param res      HTTP 응답
     * @param status   HTTP 상태 코드
     * @param code     플랫폼 오류 코드
     * @param detail   오류 상세 메시지
     * @param instance 요청 URI
     * @throws IOException 응답 스트림 쓰기 실패 시
     */
    private void writeProblem(HttpServletResponse res, HttpStatus status, String code, String detail, String instance)
            throws IOException {
        res.setStatus(status.value());
        res.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        res.setCharacterEncoding("UTF-8");
        ProblemDetail pd = GlobalExceptionHandler.problem(status, code, detail, instance);
        objectMapper.writeValue(res.getWriter(), pd);
    }

    /** 모든 응답에서 지연 로딩되는 CsrfToken을 강제 해석해 XSRF-TOKEN 쿠키가 발급되도록 보장한다. */
    private static class CsrfCookieFilter extends OncePerRequestFilter {
        @Override
        protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
                throws ServletException, IOException {
            CsrfToken token = (CsrfToken) req.getAttribute(CsrfToken.class.getName());
            if (token != null) {
                token.getToken();
            }
            chain.doFilter(req, res);
        }
    }
}
