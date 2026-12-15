package com.sensorplatform.controller;

import com.sensorplatform.mapper.SystemMapper;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/health")
public class HealthController {

    private final SystemMapper systemMapper;

    public HealthController(SystemMapper systemMapper) {
        this.systemMapper = systemMapper;
    }

    @GetMapping("/live")
    public Map<String, Object> live() {
        return Map.of("ok", true);
    }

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
