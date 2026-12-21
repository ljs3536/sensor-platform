package com.sensorplatform.monitor.live;

import com.sensorplatform.common.security.AppUserPrincipal;
import com.sensorplatform.user.service.RoleService;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;

/**
 * {@code /ws/monitor} 핸드셰이크 인증·권한(REST {@code GET /api/monitor/state}와 같은 기준).
 * <ul>
 *   <li>로그인 세션(JSESSIONID) 필수 — 핸드셰이크 요청도 Spring Security 필터를 거치므로 세션의 인증 정보를 그대로 쓴다.</li>
 *   <li>운영자 이상({@code can_operate}) + 페이지 권한 {@code monitor}(관리자는 통과).</li>
 *   <li>허용 MAC 필터는 세션마다 {@link MonitorHub}가 적용한다.</li>
 * </ul>
 * 다른 사이트에서 여는 연결(Origin 불일치)은 Spring 기본 동일 출처 검사로 거절된다.
 */
@Component
public class MonitorHandshakeInterceptor implements HandshakeInterceptor {

    private final RoleService roles;

    public MonitorHandshakeInterceptor(RoleService roles) {
        this.roles = roles;
    }

    @Override
    public boolean beforeHandshake(ServerHttpRequest request, ServerHttpResponse response, WebSocketHandler wsHandler,
                                   Map<String, Object> attributes) {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !(auth.getPrincipal() instanceof AppUserPrincipal user)) {
            response.setStatusCode(HttpStatus.UNAUTHORIZED);
            return false;
        }
        boolean allowed = roles.isAdmin(user) || (roles.canOperate(user) && roles.hasAnyPage(user, "monitor"));
        if (!allowed) {
            response.setStatusCode(HttpStatus.FORBIDDEN);
            return false;
        }
        attributes.put(MonitorWebSocketHandler.USER_ATTR, user);
        return true;
    }

    @Override
    public void afterHandshake(ServerHttpRequest request, ServerHttpResponse response, WebSocketHandler wsHandler,
                               Exception exception) {
        // 없음
    }
}
