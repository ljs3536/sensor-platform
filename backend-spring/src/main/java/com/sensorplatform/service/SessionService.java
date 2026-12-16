package com.sensorplatform.service;

import com.sensorplatform.mapper.SystemMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Spring Session JDBC 세션 강제 종료.
 *
 * 세션에는 로그인 시점의 AppUserPrincipal(역할 포함)이 직렬화돼 있다. 관리자가 사용자를 비활성화하거나
 * 역할을 낮추거나 비밀번호를 초기화해도 기존 세션은 그대로 남아 이전 권한으로 계속 동작한다.
 * 이런 변경 직후 그 사용자의 세션 행(SPRING_SESSION.PRINCIPAL_NAME = username)을 지워 다시 로그인하게 한다.
 */
@Service
public class SessionService {

    private static final Logger log = LoggerFactory.getLogger(SessionService.class);

    private final SystemMapper systemMapper;

    /**
     * 세션 관리 서비스를 초기화한다.
     *
     * @param systemMapper {@code SPRING_SESSION} 삭제 쿼리 매퍼
     */
    public SessionService(SystemMapper systemMapper) {
        this.systemMapper = systemMapper;
    }

    /** 해당 사용자의 모든 세션 삭제(SPRING_SESSION_ATTRIBUTES는 FK CASCADE). 삭제 건수 반환. */
    public int invalidateUser(String username) {
        if (username == null || username.isBlank()) return 0;
        try {
            // SPRING_SESSION.PRINCIPAL_NAME 일치 행을 모두 삭제해 기존 세션을 즉시 무효화한다.
            int n = systemMapper.deleteSessionsByUsername(username);
            if (n > 0) log.info("Invalidated {} session(s) for user={}", n, username);
            return n;
        } catch (Exception ex) {
            log.warn("Failed to invalidate sessions for user={}: {}", username, ex.getMessage());
            return 0;
        }
    }

    /** 현재 요청의 세션은 남기고 나머지 세션만 삭제(본인 비밀번호 변경 시). */
    public int invalidateOthers(String username, String keepSessionId) {
        if (username == null || username.isBlank()) return 0;
        try {
            return systemMapper.deleteOtherSessionsByUsername(username, keepSessionId == null ? "" : keepSessionId);
        } catch (Exception ex) {
            log.warn("Failed to invalidate other sessions for user={}: {}", username, ex.getMessage());
            return 0;
        }
    }
}
