package com.sensorplatform.common.config;

import com.sensorplatform.common.security.PagePermissionInterceptor;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * React SPA(frontend-react의 dist/) 단일 오리진 서빙(아키텍처 2.2 · 보완사항 6.2.5).
 * - dist/는 Docker 빌드 때 classpath:/static/으로 들어간다(backend-spring/Dockerfile).
 * - /assets/**: 파일 이름에 해시가 붙으므로 1년 immutable 캐시.
 * - SPA 화면 경로(/site, /monitor ...)는 index.html을 돌려주고 브라우저 라우터가 화면을 고른다. index.html은 캐시하지 않는다
 *   (새 배포 직후 옛 해시 파일을 찾지 않게).
 * - /api/**는 여기서 다루지 않는다(없는 API 경로는 기존대로 ProblemDetail 404).
 */
@Configuration
public class SpaWebConfig implements WebMvcConfigurer {

    private static final ClassPathResource INDEX = new ClassPathResource("static/index.html");
    private final PagePermissionInterceptor pagePermissionInterceptor;

    /**
     * 웹 MVC 설정을 초기화한다.
     *
     * @param pagePermissionInterceptor {@code /api/**} 요청에 동적 페이지 권한을 검사하는 인터셉터
     */
    public SpaWebConfig(PagePermissionInterceptor pagePermissionInterceptor) {
        this.pagePermissionInterceptor = pagePermissionInterceptor;
    }

    /**
     * 모든 API 경로({@code /api/**})에 페이지 기반 동적 권한 인터셉터를 등록한다.
     *
     * @param registry 인터셉터 레지스트리
     */
    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(pagePermissionInterceptor).addPathPatterns("/api/**");
    }

    /**
     * Vite 빌드 산출물({@code /assets/**})에 대해 1년 immutable 브라우저 캐시를 적용한다.
     *
     * @param registry 정적 리소스 핸들러 레지스트리
     */
    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
        registry.addResourceHandler("/assets/**")
            .addResourceLocations("classpath:/static/assets/")
            .setCacheControl(CacheControl.maxAge(Duration.ofDays(365)).cachePublic().immutable());
    }

    /**
     * React Router SPA 화면 경로 요청에 {@code static/index.html}을 반환하는 컨트롤러.
     */
    @Controller
    public static class SpaIndexController {

        /**
         * 등록된 SPA 프론트엔드 경로 요청에 {@code index.html}을 반환한다.
         * <p>
         * 배포 직후 브라우저가 구버전 해시 번들을 참조하지 않도록 {@code Cache-Control: no-cache}를 부여한다.
         *
         * @return {@code index.html} 본문 또는 빌드 파일 부재 시 404 텍스트 응답
         * @throws IOException 클래스패스 리소스 읽기 실패 시
         */
        @GetMapping({
            "/", "/login",
            "/site", "/site/**",
            "/monitor", "/monitor/**",
            "/analysis", "/analysis/**",
            "/models", "/models/**",
            "/stats", "/stats/**",
            "/devices", "/devices/**",
            "/admin", "/admin/**",
            "/settings", "/settings/**",
            "/account",
        })
        public ResponseEntity<String> index() throws IOException {
            // 빌드된 SPA 정적 리소스가 없으면 안내 메시지와 함께 404 반환
            if (!INDEX.exists()) {
                return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .contentType(MediaType.TEXT_PLAIN)
                    .body("화면 파일(index.html)이 없습니다. frontend-react를 빌드해 static/에 넣으세요(Docker 이미지는 자동).");
            }
            String html;
            try (InputStream in = INDEX.getInputStream()) {
                html = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
            return ResponseEntity.ok()
                .contentType(MediaType.TEXT_HTML)
                .header(HttpHeaders.CACHE_CONTROL, CacheControl.noCache().getHeaderValue())
                .header("X-Content-Type-Options", "nosniff")
                .body(html);
        }
    }
}
