package com.sensorplatform.live;

import com.sensorplatform.config.AppProperties;
import com.sensorplatform.error.ApiException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * ingestor → Spring 실시간 이벤트 수신(내부 전용, {@code X-Internal-Token}). 받은 이벤트는 {@link MonitorHub}로 넘기고 바로 응답한다.
 * 외부 노출 포트는 spring-api 하나뿐이므로 토큰이 유일한 보호 수단이다(상수 시간 비교).
 */
@RestController
public class LiveEventController {

    private static final int MAX_EVENTS = 2000;

    private final MonitorHub hub;
    private final AppProperties props;

    public LiveEventController(MonitorHub hub, AppProperties props) {
        this.hub = hub;
        this.props = props;
    }

    @PostMapping("/internal/live/events")
    public Map<String, Object> events(
            @RequestHeader(value = "X-Internal-Token", required = false) String token,
            @RequestBody(required = false) Map<String, Object> body) {
        String expected = props.getInternalToken();
        if (token == null || expected == null || expected.isEmpty()
                || !MessageDigest.isEqual(token.getBytes(StandardCharsets.UTF_8), expected.getBytes(StandardCharsets.UTF_8))) {
            throw ApiException.unauthorized("INTERNAL_TOKEN", "유효하지 않은 X-Internal-Token 입니다.");
        }
        List<Map<String, Object>> events = new ArrayList<>();
        if (body != null && body.get("events") instanceof List<?> raw) {
            for (Object o : raw) {
                if (events.size() >= MAX_EVENTS) break;
                if (o instanceof Map<?, ?> m) {
                    Map<String, Object> ev = new LinkedHashMap<>();
                    m.forEach((k, v) -> ev.put(String.valueOf(k), v));
                    events.add(ev);
                }
            }
        }
        hub.onEvents(events);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("accepted", events.size());
        out.put("sessions", hub.sessionCount());
        return out;
    }
}
