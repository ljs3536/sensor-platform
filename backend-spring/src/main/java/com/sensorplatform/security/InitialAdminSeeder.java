package com.sensorplatform.security;

import com.sensorplatform.config.AppProperties;
import com.sensorplatform.mapper.UserGroupMapper;
import java.util.HashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

/**
 * 최초 기동 시 기본 관리자({@code ADMIN}) 계정을 자동 생성하는 애플리케이션 러너.
 * <p>
 * DDL 설계서 3장 정책에 따라 {@code app_user} 테이블이 완전히 비어 있을 때만
 * {@link AppProperties} 환경변수 설정값으로 초기 {@code ADMIN} 계정 1건을 BCrypt 해시로 시딩한다.
 */
@Component
public class InitialAdminSeeder implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(InitialAdminSeeder.class);

    private final UserGroupMapper userGroupMapper;
    private final PasswordEncoder passwordEncoder;
    private final AppProperties props;

    /**
     * 초기 관리자 시더를 초기화한다.
     *
     * @param userGroupMapper 사용자 조회·등록 매퍼
     * @param passwordEncoder BCrypt 비밀번호 인코더
     * @param props           초기 관리자 계정 설정 프로퍼티
     */
    public InitialAdminSeeder(UserGroupMapper userGroupMapper, PasswordEncoder passwordEncoder, AppProperties props) {
        this.userGroupMapper = userGroupMapper;
        this.passwordEncoder = passwordEncoder;
        this.props = props;
    }

    /**
     * 애플리케이션 기동 직후 {@code app_user} 건수를 확인하고, 0건이면 초기 ADMIN 계정을 등록한다.
     *
     * @param args 애플리케이션 실행 인자
     */
    @Override
    public void run(ApplicationArguments args) {
        // 이미 사용자가 1명이라도 존재하면 재시딩하지 않고 종료한다.
        if (userGroupMapper.countUsers() > 0) {
            return;
        }
        String username = props.getInitAdminUsername().trim();
        String password = props.getInitAdminPassword();
        String displayName = props.getInitAdminDisplayName();
        Map<String, Object> param = new HashMap<>();
        param.put("username", username);
        param.put("passwordHash", passwordEncoder.encode(password));
        param.put("displayName", displayName);
        param.put("role", "ADMIN");
        userGroupMapper.insertUser(param);
        log.info("Initialized default ADMIN account: username={}", username);
    }
}
