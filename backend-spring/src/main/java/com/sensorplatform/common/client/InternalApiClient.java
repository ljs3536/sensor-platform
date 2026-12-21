package com.sensorplatform.common.client;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sensorplatform.common.config.AppProperties;
import com.sensorplatform.common.error.ApiException;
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

/**
 * 내부 마이크로서비스({@code sensor-ingestor}, {@code sensor-ai})와의 동기 HTTP 통신을 담당하는 프록시 클라이언트.
 * <p>
 * 모든 요청에 내부 인증 헤더({@code X-Internal-Token})를 자동 주입하고,
 * 업스트림의 HTTP 4xx/5xx 및 네트워크 연결 실패를 플랫폼 표준 {@link ApiException}으로 변환한다.
 */
@Component
public class InternalApiClient {

    /** JSON 응답 본문을 Map 구조로 역직렬화하기 위한 Jackson 타입 참조. */
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private final AppProperties props;
    private final ObjectMapper objectMapper;
    private final HttpClient sharedHttpClient;

    /**
     * 내부 API 클라이언트를 초기화한다.
     *
     * @param props        내부 서비스 URL 및 토큰 설정
     * @param objectMapper JSON 직렬화/역직렬화 매퍼
     */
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

    /**
     * 지정된 베이스 URL과 읽기 타임아웃으로 {@link RestClient} 인스턴스를 생성한다.
     *
     * @param baseUrl     대상 내부 서비스 베이스 URL
     * @param readTimeout 응답 대기 타임아웃
     * @return 내부 인증 헤더가 설정된 {@link RestClient}
     */
    private RestClient client(String baseUrl, Duration readTimeout) {
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(sharedHttpClient);
        factory.setReadTimeout(readTimeout);
        return RestClient.builder()
                .baseUrl(baseUrl)
                .requestFactory(factory)
                .defaultHeader("X-Internal-Token", props.getInternalToken())
                .build();
    }

    /**
     * {@code sensor-ingestor} 내부 API를 호출한다.
     *
     * @param method  HTTP 메서드
     * @param path    요청 경로(쿼리스트링 포함 가능)
     * @param body    JSON 요청 본문(없으면 {@code null})
     * @param timeout 응답 읽기 타임아웃
     * @return 응답 JSON 맵
     */
    public Map<String, Object> callIngestor(HttpMethod method, String path, Object body, Duration timeout) {
        return execute(props.getIngestorUrl(), "sensor-ingestor", method, path, body, timeout);
    }

    /**
     * {@code sensor-ai} 내부 API를 호출한다.
     *
     * @param method  HTTP 메서드
     * @param path    요청 경로(쿼리스트링 포함 가능)
     * @param body    JSON 요청 본문(없으면 {@code null})
     * @param timeout 응답 읽기 타임아웃
     * @return 응답 JSON 맵
     */
    public Map<String, Object> callCompute(HttpMethod method, String path, Object body, Duration timeout) {
        return execute(props.getComputeAiUrl(), "sensor-ai", method, path, body, timeout);
    }

    /**
     * 대상 내부 서비스의 {@code /health/ready} 준비 상태를 점검한다.
     * <p>
     * 503 응답도 본문을 그대로 유지하여 준비 불가 사유를 화면에 노출하며,
     * 연결 실패 시 예외를 던지지 않고 {@code {ok: false, reachable: false}}를 반환해 헬스 화면이 정상 응답하도록 보장한다.
     *
     * @param compute {@code true}이면 {@code sensor-ai}, {@code false}이면 {@code sensor-ingestor} 점검
     * @param timeout 헬스 프로브 타임아웃
     * @return 준비 상태·도달 가능 여부를 포함한 맵
     */
    public Map<String, Object> probeReady(boolean compute, Duration timeout) {
        String base = compute ? props.getComputeAiUrl() : props.getIngestorUrl();
        try {
            String raw = client(base, timeout).get().uri("/health/ready").retrieve().body(String.class);
            Map<String, Object> out = new java.util.LinkedHashMap<>(raw == null || raw.isBlank() ? Map.of() : objectMapper.readValue(raw, MAP_TYPE));
            out.put("reachable", true);
            return out;
        } catch (RestClientResponseException ex) {
            // HTTP 오류 응답(예: 503 Service Unavailable)은 서버가 도달 가능함을 표시하고 상세 본문을 병합한다.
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
            // 타임아웃·네트워크 단절 등 연결 자체가 불가능한 경우 reachable=false로 보고한다.
            Map<String, Object> out = new java.util.LinkedHashMap<>();
            out.put("ok", false);
            out.put("reachable", false);
            out.put("error", ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage());
            return out;
        }
    }

    /**
     * 내부 서비스에 실제 HTTP 요청을 전송하고 응답 본문을 파싱하거나 예외를 표준 {@link ApiException}으로 매핑한다.
     *
     * @param baseUrl     대상 서비스 베이스 URL
     * @param serviceName 에러 메시지에 표시할 서비스 명칭
     * @param method      HTTP 메서드
     * @param path        요청 URI 경로
     * @param body        JSON 직렬화할 본문 객체(선택)
     * @param timeout     읽기 타임아웃
     * @return 파싱된 JSON 응답 맵(빈 본문이면 {@code {ok: true}})
     */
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
            // 업스트림의 400/404/409 오류는 클라이언트 오류로 투명하게 전달하고, 그 외 상태 코드는 502로 감싼다.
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
            // 소켓 연결 거부 또는 타임아웃 발생 시 503 Service Unavailable 반환
            throw ApiException.upstream(HttpStatus.SERVICE_UNAVAILABLE, serviceName + " 서버에 연결할 수 없습니다.");
        } catch (ApiException ex) {
            throw ex;
        } catch (Exception ex) {
            throw ApiException.upstream(HttpStatus.BAD_GATEWAY, serviceName + " 통신 오류: " + ex.getMessage());
        }
    }

    /**
     * 업스트림 오류 응답 본문에서 사람이 읽을 수 있는 오류 메시지({@code detail} 또는 {@code error})를 추출한다.
     *
     * @param body     원본 응답 본문 문자열
     * @param fallback 본문이 비어 있거나 파싱 불가 시 사용할 기본 메시지
     * @return 추출된 오류 상세 메시지(최대 300자)
     */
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
