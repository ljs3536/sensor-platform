package com.sensorplatform.site.job;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sensorplatform.site.job.SiteWatchStore.SiteEvent;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * {@code alarm}/{@code lost} 전이 통지 훅(이메일·SMS·사내 메신저 확장 지점).
 * 기본은 {@link LogAlertNotifier}, {@code ALERT_WEBHOOK_URL}이 있으면 {@link WebhookAlertNotifier}도 함께 쓴다.
 */
public interface AlertNotifier {

    void notify(SiteEvent event);

    /** 통지 JSON 본문. 필드명은 Python {@code WebhookAlertNotifier}와 같다(수신 측 호환). */
    static Map<String, Object> payload(SiteEvent e) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", e.id());
        m.put("mac", e.mac());
        m.put("name", e.name());
        m.put("kind", e.kind());
        m.put("prev_state", e.prevState());
        m.put("state", e.state());
        m.put("link", e.link());
        m.put("alarm", e.alarm());
        m.put("ai", e.ai());
        m.put("reason", reason(e));
        m.put("changed_at", e.changedAt());
        return m;
    }

    /** 사유 문자열: 초음파 AI 알람, 진동 ISO SRSS 알람, 진동 AI 판정을 구분해 표기한다(설계 5.4). */
    static String reason(SiteEvent e) {
        StringBuilder sb = new StringBuilder();
        if ("over".equals(e.alarm()) || "warn".equals(e.alarm())) {
            if ("ULTRASONIC".equalsIgnoreCase(e.kind())) {
                sb.append("[초음파 AI] ").append(e.alarm());
            } else {
                sb.append("[ISO SRSS] ").append(e.alarm());
            }
        }
        if ("over".equals(e.ai())) {
            if (sb.length() > 0) sb.append(' ');
            sb.append("[AI 이상] 연속 이상 판정");
        }
        if (sb.length() == 0 && "lost".equals(e.state())) sb.append("[연결] 수신 끊김");
        return sb.toString();
    }

    /** WARN 로그로 남긴다. */
    final class LogAlertNotifier implements AlertNotifier {
        private static final Logger log = LoggerFactory.getLogger("com.sensorplatform.jobs.site.ALERT");

        @Override
        public void notify(SiteEvent e) {
            log.warn("[ALERT] mac={}({}) kind={} {} -> {} (link={}, alarm={}, ai={}, at={}) {}",
                    e.mac(), e.name().isEmpty() ? "-" : e.name(), e.kind().isEmpty() ? "-" : e.kind(),
                    e.prevState(), e.state(), e.link(), e.alarm(), e.ai(), e.changedAt(), reason(e));
        }
    }

    /** HTTP POST JSON. 실패해도 감시는 계속하고 경고 로그만 남긴다. */
    final class WebhookAlertNotifier implements AlertNotifier {
        private static final Logger log = LoggerFactory.getLogger(WebhookAlertNotifier.class);
        private final String url;
        private final ObjectMapper mapper;
        private final HttpClient http;

        public WebhookAlertNotifier(String url, ObjectMapper mapper) {
            this.url = url;
            this.mapper = mapper;
            this.http = HttpClient.newBuilder()
                    .version(HttpClient.Version.HTTP_1_1)
                    .connectTimeout(Duration.ofSeconds(5))
                    .build();
        }

        @Override
        public void notify(SiteEvent e) {
            try {
                HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                        .timeout(Duration.ofSeconds(5))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(payload(e)), StandardCharsets.UTF_8))
                        .build();
                HttpResponse<Void> res = http.send(req, HttpResponse.BodyHandlers.discarding());
                if (res.statusCode() >= 400) log.warn("Webhook alert delivery failed ({}): HTTP {}", url, res.statusCode());
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            } catch (Exception ex) {
                log.warn("Webhook alert delivery failed ({}): {}", url, ex.toString());
            }
        }
    }
}
