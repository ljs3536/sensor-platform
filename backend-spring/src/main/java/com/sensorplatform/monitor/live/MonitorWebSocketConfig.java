package com.sensorplatform.monitor.live;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;
import org.springframework.web.socket.server.standard.ServletServerContainerFactoryBean;
import org.springframework.web.socket.server.support.HttpSessionHandshakeInterceptor;

/** {@code /ws/monitor} 등록. 허용 출처를 따로 지정하지 않아 같은 출처(SPA를 서빙하는 이 서버)만 연결할 수 있다. */
@Configuration
@EnableWebSocket
public class MonitorWebSocketConfig implements WebSocketConfigurer {

    private final MonitorWebSocketHandler handler;
    private final MonitorHandshakeInterceptor auth;

    public MonitorWebSocketConfig(MonitorWebSocketHandler handler, MonitorHandshakeInterceptor auth) {
        this.handler = handler;
        this.auth = auth;
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        // HttpSessionHandshakeInterceptor: HTTP 세션 ID를 WebSocket 속성으로 복사(로그아웃·만료 감지용)
        registry.addHandler(handler, "/ws/monitor").addInterceptors(new HttpSessionHandshakeInterceptor(), auth);
    }

    /** 클라이언트 메시지는 작다(subscribe/ping). 서버→클라이언트 그래프는 수백 KB까지 갈 수 있다. */
    @Bean
    public ServletServerContainerFactoryBean createWebSocketContainer() {
        ServletServerContainerFactoryBean c = new ServletServerContainerFactoryBean();
        c.setMaxTextMessageBufferSize(64 * 1024);
        c.setMaxSessionIdleTimeout(120_000L); // 30초 ping이 끊기면 2분 뒤 정리
        return c;
    }
}
