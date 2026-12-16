package com.sensorplatform.controller;

import com.sensorplatform.mapper.SystemMapper;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Kubernetes/Docker 헬스체크용 라이브니스({@code /live}) 및 레디니스({@code /ready}) 프로브 컨트롤러({@code /api/health}).
 * <p>
 * {@code SecurityConfig}에서 비인증 허용으로 공개되어 있으며, {@code /ready}는 MariaDB 연결을 실제 핑으로 점검한다.
 */
@RestController
@RequestMapping("/api/health")
public class HealthController {

    private final SystemMapper systemMapper;

    /**
     * 헬스체크 컨트롤러를 초기화한다.
     *
     * @param systemMapper DB 연결 핑 쿼리 매퍼
     */
    public HealthController(SystemMapper systemMapper) {
        this.systemMapper = systemMapper;
    }

    /** 프로세스 생존 여부(Liveness Probe)를 즉시 200 OK로 응답한다. */
    @GetMapping("/live")
    public Map<String, Object> live() {
        return Map.of("ok", true);
    }

    /** MariaDB 연결 가능 여부(Readiness Probe)를 점검해 정상 시 200, 장애 시 503을 반환한다. */
    @GetMapping("/ready")
    public ResponseEntity<Map<String, Object>> ready() {
        try {
            systemMapper.ping();
            return ResponseEntity.ok(Map.of("ok", true, "db_ok", true));
        } catch (Exception ex) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("ok", false, "db_ok", false, "error", ex.getMessage() == null ? "DB unavailable" : ex.getMessage()));
        }
    }
}
