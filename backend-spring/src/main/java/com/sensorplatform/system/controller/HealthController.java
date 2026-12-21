package com.sensorplatform.system.controller;

import com.sensorplatform.system.dto.HealthResponse;
import com.sensorplatform.system.service.HealthService;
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

    private final HealthService healthService;

    public HealthController(HealthService healthService) {
        this.healthService = healthService;
    }

    /** 프로세스 생존 여부(Liveness Probe)를 즉시 200 OK로 응답한다. */
    @GetMapping("/live")
    public HealthResponse live() {
        HealthResponse out = new HealthResponse();
        out.setOk(true);
        return out;
    }

    /** MariaDB 연결 가능 여부(Readiness Probe)를 점검해 정상 시 200, 장애 시 503을 반환한다. */
    @GetMapping("/ready")
    public ResponseEntity<HealthResponse> ready() {
        HealthResponse out = new HealthResponse();
        try {
            healthService.pingDatabase();
            out.setOk(true);
            out.setDbOk(true);
            return ResponseEntity.ok(out);
        } catch (Exception ex) {
            out.setOk(false);
            out.setDbOk(false);
            out.setError(ex.getMessage() == null ? "DB unavailable" : ex.getMessage());
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(out);
        }
    }
}
