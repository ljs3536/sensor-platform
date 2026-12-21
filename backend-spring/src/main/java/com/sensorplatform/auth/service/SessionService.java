package com.sensorplatform.auth.service;

import com.sensorplatform.common.security.AppUserPrincipal;

/**
 * Spring Session JDBC 세션 강제 종료.
 *
 * 세션에는 로그인 시점의 AppUserPrincipal(역할 포함)이 직렬화돼 있다. 관리자가 사용자를 비활성화하거나
 * 역할을 낮추거나 비밀번호를 초기화해도 기존 세션은 그대로 남아 이전 권한으로 계속 동작한다.
 * 이런 변경 직후 그 사용자의 세션 행(SPRING_SESSION.PRINCIPAL_NAME = username)을 지워 다시 로그인하게 한다.
 */
public interface SessionService {


    /** 해당 사용자의 모든 세션 삭제(SPRING_SESSION_ATTRIBUTES는 FK CASCADE). 삭제 건수 반환. */
    int invalidateUser(String username);


    /** 현재 요청의 세션은 남기고 나머지 세션만 삭제(본인 비밀번호 변경 시). */
    int invalidateOthers(String username, String keepSessionId);
}
