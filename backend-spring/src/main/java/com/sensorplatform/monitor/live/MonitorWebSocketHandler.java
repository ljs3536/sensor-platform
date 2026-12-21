package com.sensorplatform.monitor.live;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sensorplatform.common.security.AppUserPrincipal;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;
import org.springframework.web.socket.server.support.HttpSessionHandshakeInterceptor;

/**
 * {@code /ws/monitor} 메시지 처리. 인증·권한은 핸드셰이크에서 끝났다({@link MonitorHandshakeInterceptor}).
 * <p>
 * 클라이언트 → 서버:
 * <ul>
 *   <li>{@code {"type":"subscribe","mac":"AA:.."}}: 그래프를 볼 MAC(빈 값이면 최근 수신 장비 따라가기)</li>
 *   <li>{@code {"type":"view"}}: 보기 옵션을 저장했으니 그래프를 다시 계산해 달라</li>
 *   <li>{@code {"type":"ping"}}: 30초 하트비트 → {@code pong}</li>
 * </ul>
 */
@Component
public class MonitorWebSocketHandler extends TextWebSocketHandler {

    static final String USER_ATTR = "monitor.user";
    private static final int MAX_CLIENT_MESSAGE = 4096;
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private final MonitorHub hub;
    private final ObjectMapper mapper;

    public MonitorWebSocketHandler(MonitorHub hub, ObjectMapper mapper) {
        this.hub = hub;
        this.mapper = mapper;
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        AppUserPrincipal user = (AppUserPrincipal) session.getAttributes().get(USER_ATTR);
        Object httpId = session.getAttributes().get(HttpSessionHandshakeInterceptor.HTTP_SESSION_ID_ATTR_NAME);
        hub.open(session, user, httpId == null ? null : String.valueOf(httpId));
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) throws Exception {
        if (message.getPayloadLength() > MAX_CLIENT_MESSAGE) {
            session.close(CloseStatus.TOO_BIG_TO_PROCESS);
            return;
        }
        Map<String, Object> msg;
        try {
            msg = mapper.readValue(message.getPayload(), MAP_TYPE);
        } catch (Exception ex) {
            return; // 잘못된 메시지는 무시
        }
        String type = String.valueOf(msg.getOrDefault("type", ""));
        switch (type) {
            case "subscribe" -> {
                String err = hub.subscribe(session, msg.get("mac") == null ? "" : String.valueOf(msg.get("mac")));
                if (err != null) reply(session, Map.of("type", "error", "code", "FORBIDDEN_MAC", "message", err));
            }
            case "view" -> hub.refreshGraph(session);
            case "ping" -> reply(session, Map.of("type", "pong"));
            default -> {
                // 모르는 메시지 무시
            }
        }
    }

    private void reply(WebSocketSession session, Map<String, Object> body) {
        hub.reply(session, new LinkedHashMap<>(body));
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        hub.close(session);
    }

    @Override
    public void handleTransportError(WebSocketSession session, Throwable exception) {
        hub.close(session);
    }
}
