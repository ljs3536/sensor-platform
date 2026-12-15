package com.sensorplatform.controller;

import com.sensorplatform.client.InternalApiClient;
import com.sensorplatform.security.AppUserPrincipal;
import com.sensorplatform.service.AccessControlService;
import com.sensorplatform.service.AuditService;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Duration;
import java.util.Map;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 누적 CSV(source='csv') DB 가져오기 (/api/import, ADMIN 전용, ingestor 단일 쓰기 큐 경유). */
@RestController
@RequestMapping("/api/import")
public class ImportController {

    private final InternalApiClient internal;
    private final AccessControlService access;
    private final AuditService audit;

    public ImportController(InternalApiClient internal, AccessControlService access, AuditService audit) {
        this.internal = internal;
        this.access = access;
        this.audit = audit;
    }

    @GetMapping("/csv/status")
    public Map<String, Object> status(@AuthenticationPrincipal AppUserPrincipal user) {
        access.requireAdmin(user);
        return internal.callIngestor(HttpMethod.GET, "/internal/ingestor/import/csv/status", null, Duration.ofSeconds(5));
    }

    @PostMapping("/csv")
    public ResponseEntity<Map<String, Object>> start(@AuthenticationPrincipal AppUserPrincipal user, HttpServletRequest req) {
        access.requireAdmin(user);
        Map<String, Object> res = internal.callIngestor(HttpMethod.POST, "/internal/ingestor/import/csv", Map.of(), Duration.ofSeconds(5));
        audit.record(user, "CSV_IMPORT_START", "", Map.of(), req);
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(res);
    }
}
