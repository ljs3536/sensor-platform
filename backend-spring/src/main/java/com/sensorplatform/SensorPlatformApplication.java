package com.sensorplatform;

import java.util.TimeZone;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.security.servlet.UserDetailsServiceAutoConfiguration;

/** 로그인은 AuthController가 app_user로 직접 처리하므로 기본 인메모리 사용자(생성 비밀번호 로그 출력)는 끈다. */
@SpringBootApplication(exclude = UserDetailsServiceAutoConfiguration.class)
@MapperScan("com.sensorplatform.mapper")
public class SensorPlatformApplication {

    public static void main(String[] args) {
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Seoul"));
        SpringApplication.run(SensorPlatformApplication.class, args);
    }
}
