package com.sensorplatform.client;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sensorplatform.config.AppProperties;
import com.sensorplatform.error.ApiException;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Map;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

/** sensor-ingestor / sensor-compute-ai 내부 HTTP 통신 클라이언트 (X-Internal-Token 자동 주입). */
@Component
public class InternalApiClient {

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private final AppProperties props;
    private final ObjectMapper objectMapper;
    private final HttpClient sharedHttpClient;

    public InternalApiClient(AppProperties props, ObjectMapper objectMapper) {
        this.props = props;
        this.objectMapper = objectMapper;
        // 내부 서비스(uvicorn)는 평문 HTTP/1.1이다. JDK 기본값(HTTP_2)은 본문 있는 요청에
        // "Upgrade: h2c"를 붙여 uvicorn이 400(Invalid HTTP request)으로 거절하므로 1.1로 고정한다.
        this.sharedHttpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(3))
                .build();
    }

    private RestClient client(String baseUrl, Duration readTimeout) {
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(sharedHttpClient);
        factory.setReadTimeout(readTimeout);
        return RestClient.builder()
                .baseUrl(baseUrl)
                .requestFactory(factory)
                .defaultHeader("X-Internal-Token", props.getInternalToken())
                .build();
    }

    public Map<String, Object> callIngestor(HttpMethod method, String path, Object body, Duration timeout) {
        return execute(props.getIngestorUrl(), "sensor-ingestor", method, path, body, timeout);
    }

    public Map<String, Object> callCompute(HttpMethod method, String path, Object body, Duration timeout) {
        return execute(props.getComputeAiUrl(), "sensor-compute-ai", method, path, body, timeout);
    }

    /**
     * /health/ready 조회. 503도 본문을 그대로 돌려주고(준비 안 됨 사유 표시용), 연결 실패는 {ok:false, reachable:false}.
     * 예외를 던지지 않는다(상태 화면이 내부 서비스 장애에도 응답하도록).
     */
    public Map<String, Object> probeReady(boolean compute, Duration timeout) {
        String base = compute ? props.getComputeAiUrl() : props.getIngestorUrl();
        try {
            String raw = client(base, timeout).get().uri("/health/ready").retrieve().body(String.class);
            Map<String, Object> out = new java.util.LinkedHashMap<>(raw == null || raw.isBlank() ? Map.of() : objectMapper.readValue(raw, MAP_TYPE));
            out.put("reachable", true);
            return out;
        } catch (RestClientResponseException ex) {
            Map<String, Object> out = new java.util.LinkedHashMap<>();
            try {
                out.putAll(objectMapper.readValue(ex.getResponseBodyAsString(), MAP_TYPE));
            } catch (Exception ignored) {
            }
            out.put("ok", false);
            out.put("reachable", true);
            out.put("httpStatus", ex.getStatusCode().value());
            return out;
        } catch (Exception ex) {
            Map<String, Object> out = new java.util.LinkedHashMap<>();
            out.put("ok", false);
            out.put("reachable", false);
            out.put("error", ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage());
            return out;
        }
    }

    private Map<String, Object> execute(
            String baseUrl, String serviceName, HttpMethod method, String path, Object body, Duration timeout) {
        try {
            RestClient.RequestBodySpec spec = client(baseUrl, timeout).method(method).uri(path);
            if (body != null) {
                spec = spec.contentType(MediaType.APPLICATION_JSON).body(body);
            }
            String raw = spec.retrieve().body(String.class);
            if (raw == null || raw.isBlank()) {
                return Map.of("ok", true);
            }
            return objectMapper.readValue(raw, MAP_TYPE);
        } catch (RestClientResponseException ex) {
            int code = ex.getStatusCode().value();
            String detail = extractDetail(ex.getResponseBodyAsString(), ex.getStatusText());
            if (code == 400) {
                throw ApiException.badRequest(detail);
            }
            if (code == 404) {
                throw ApiException.notFound(detail);
            }
            if (code == 409) {
                throw ApiException.conflict("UPSTREAM_CONFLICT", detail);
            }
            throw ApiException.upstream(HttpStatus.BAD_GATEWAY, serviceName + " 오류(" + code + "): " + detail);
        } catch (ResourceAccessException ex) {
            throw ApiException.upstream(HttpStatus.SERVICE_UNAVAILABLE, serviceName + " 서버에 연결할 수 없습니다.");
        } catch (ApiException ex) {
            throw ex;
        } catch (Exception ex) {
            throw ApiException.upstream(HttpStatus.BAD_GATEWAY, serviceName + " 통신 오류: " + ex.getMessage());
        }
    }

    private String extractDetail(String body, String fallback) {
        if (body == null || body.isBlank()) {
            return fallback == null ? "요청 실패" : fallback;
        }
        try {
            Map<String, Object> map = objectMapper.readValue(body, MAP_TYPE);
            Object d = map.get("detail");
            if (d != null) return String.valueOf(d);
            Object e = map.get("error");
            if (e != null) return String.valueOf(e);
        } catch (Exception ignored) {
        }
        return body.length() > 300 ? body.substring(0, 300) : body;
    }
}
