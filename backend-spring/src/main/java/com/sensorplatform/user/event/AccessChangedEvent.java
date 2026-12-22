package com.sensorplatform.user.event;

import java.util.Set;

/**
 * 사용자·센서 그룹·역할·세션 권한 변경 이벤트.
 * <p>
 * {@code usernames}가 비어 있으면 열린 모든 실시간 모니터링 세션이 대상이며,
 * 지정된 사용자명이 있으면 해당 사용자의 세션만 즉시 재확인한다.
 */
public record AccessChangedEvent(Set<String> usernames) {

    public AccessChangedEvent {
        usernames = usernames == null ? Set.of() : Set.copyOf(usernames);
    }

    /** 전체 접속 세션을 대상으로 하는 권한 변경 이벤트를 생성한다. */
    public static AccessChangedEvent all() {
        return new AccessChangedEvent(Set.of());
    }

    /** 특정 사용자 1명을 대상으로 하는 권한 변경 이벤트를 생성한다. */
    public static AccessChangedEvent ofUser(String username) {
        return username == null || username.isBlank() ? all() : new AccessChangedEvent(Set.of(username));
    }

    /** 지정한 사용자명이 이 이벤트의 재확인 대상인지 반환한다. */
    public boolean matches(String username) {
        return usernames.isEmpty() || (username != null && usernames.contains(username));
    }
}
