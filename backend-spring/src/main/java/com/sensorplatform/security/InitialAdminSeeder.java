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

/** DDL 설계서 3장 하단: 최초 기동 시 app_user가 비어 있으면 환경변수로 초기 ADMIN 계정 1건 생성. */
@Component
public class InitialAdminSeeder implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(InitialAdminSeeder.class);

    private final UserGroupMapper userGroupMapper;
    private final PasswordEncoder passwordEncoder;
    private final AppProperties props;

    public InitialAdminSeeder(UserGroupMapper userGroupMapper, PasswordEncoder passwordEncoder, AppProperties props) {
        this.userGroupMapper = userGroupMapper;
        this.passwordEncoder = passwordEncoder;
        this.props = props;
    }

    @Override
    public void run(ApplicationArguments args) {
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
