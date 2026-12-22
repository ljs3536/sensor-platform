package com.sensorplatform.auth.service.impl;

import com.sensorplatform.auth.service.SessionService;
import com.sensorplatform.system.mapper.SystemMapper;
import com.sensorplatform.user.event.AccessChangedEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;

/** {@link SessionService} 구현. */
@Service("sessionService")
public class SessionServiceImpl implements SessionService {

    private static final Logger log = LoggerFactory.getLogger(SessionServiceImpl.class);

    private final SystemMapper systemMapper;
    private final ApplicationEventPublisher events;

    /**
     * 세션 관리 서비스를 초기화한다.
     *
     * @param systemMapper {@code SPRING_SESSION} 삭제 쿼리 매퍼
     * @param events       권한·세션 변경 이벤트 발행기
     */
    public SessionServiceImpl(SystemMapper systemMapper, ApplicationEventPublisher events) {
        this.systemMapper = systemMapper;
        this.events = events;
    }

    /** 해당 사용자의 모든 세션 삭제(SPRING_SESSION_ATTRIBUTES는 FK CASCADE). 삭제 건수 반환. */
    @Override
    public int invalidateUser(String username) {
        if (username == null || username.isBlank()) return 0;
        try {
            // SPRING_SESSION.PRINCIPAL_NAME 일치 행을 모두 삭제해 기존 세션을 즉시 무효화한다.
            int n = systemMapper.deleteSessionsByUsername(username);
            if (n > 0) {
                log.info("Invalidated {} session(s) for user={}", n, username);
                events.publishEvent(AccessChangedEvent.ofUser(username));
            }
            return n;
        } catch (Exception ex) {
            log.warn("Failed to invalidate sessions for user={}: {}", username, ex.getMessage());
            return 0;
        }
    }

    /** 현재 요청의 세션은 남기고 나머지 세션만 삭제(본인 비밀번호 변경 시). */
    @Override
    public int invalidateOthers(String username, String keepSessionId) {
        if (username == null || username.isBlank()) return 0;
        try {
            int n = systemMapper.deleteOtherSessionsByUsername(username, keepSessionId == null ? "" : keepSessionId);
            if (n > 0) {
                events.publishEvent(AccessChangedEvent.ofUser(username));
            }
            return n;
        } catch (Exception ex) {
            log.warn("Failed to invalidate other sessions for user={}: {}", username, ex.getMessage());
            return 0;
        }
    }
}
