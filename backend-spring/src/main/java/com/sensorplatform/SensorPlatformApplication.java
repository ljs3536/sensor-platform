package com.sensorplatform;

import java.util.TimeZone;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.security.servlet.UserDetailsServiceAutoConfiguration;

/**
 * 센서 플랫폼 백엔드(Spring Boot) 메인 진입점 애플리케이션 클래스.
 * <p>
 * - 로그인 인증은 {@code AuthController}가 DB의 {@code app_user} 테이블로 직접 처리하므로,
 *   Spring Security의 기본 인메모리 사용자 자동 설정({@link UserDetailsServiceAutoConfiguration})을 비활성화한다.
 * - {@code com.sensorplatform.mapper} 패키지의 MyBatis 매퍼 인터페이스를 자동 스캔한다.
 */
@SpringBootApplication(exclude = UserDetailsServiceAutoConfiguration.class)
@MapperScan("com.sensorplatform.mapper")
public class SensorPlatformApplication {

    /**
     * Spring Boot 애플리케이션을 기동한다.
     *
     * @param args 커맨드라인 실행 인자
     */
    public static void main(String[] args) {
        // DB·로그·API 타임스탬프 기준 시간대를 한국 표준시(KST)로 고정한다.
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Seoul"));
        SpringApplication.run(SensorPlatformApplication.class, args);
    }
}
