package com.sensorplatform.config;

import com.sensorplatform.security.PagePermissionInterceptor;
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

    public SpaWebConfig(PagePermissionInterceptor pagePermissionInterceptor) {
        this.pagePermissionInterceptor = pagePermissionInterceptor;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(pagePermissionInterceptor).addPathPatterns("/api/**");
    }

    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
        registry.addResourceHandler("/assets/**")
            .addResourceLocations("classpath:/static/assets/")
            .setCacheControl(CacheControl.maxAge(Duration.ofDays(365)).cachePublic().immutable());
    }

    /** SPA 화면 경로 → index.html. */
    @Controller
    public static class SpaIndexController {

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
        })
        public ResponseEntity<String> index() throws IOException {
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
