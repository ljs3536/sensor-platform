package com.sensorplatform.auth.service;

import com.sensorplatform.auth.dto.MeResponse;
import com.sensorplatform.common.error.ApiException;
import com.sensorplatform.common.security.AppUserPrincipal;

/**
 * 로그인 인증(계정 잠금·비활성·실패 횟수 관리)과 로그인 사용자 정보, 본인 비밀번호 변경.
 * 세션 발급·무효화와 SecurityContext 저장은 웹 계층(AuthController)이 맡는다.
 */
public interface AuthService {

    /**
     * 아이디·비밀번호를 검증한다. 실패·잠금·비활성 이벤트는 감사 로그에 남기고 401 {@code ApiException}을 던진다.
     *
     * @param ip 클라이언트 IP(감사 로그)
     * @return 인증된 사용자 주체
     */
    AppUserPrincipal authenticate(String username, String password, String ip);

    /** 로그인 사용자의 역할·허용 페이지·소속 그룹 정보 */
    MeResponse me(AppUserPrincipal user);

    /**
     * 현재 비밀번호를 확인하고 새 비밀번호로 바꾼 뒤, 지금 세션을 제외한 다른 세션을 모두 끝낸다.
     *
     * @param keepSessionId 유지할 현재 세션 ID
     */
    void changePassword(AppUserPrincipal user, String currentPassword, String newPassword, String keepSessionId);
}
