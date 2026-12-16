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

/**
 * 누적 CSV({@code source='csv'}) 파일 DB 일괄 가져오기 프록시 컨트롤러({@code /api/import}).
 * <p>
 * {@code ADMIN} 전용이며, 실제 파일 파싱 및 DB 쓰기는 단일 쓰기 큐를 보유한 {@code sensor-ingestor}로 위임한다.
 */
@RestController
@RequestMapping("/api/import")
public class ImportController {

    private final InternalApiClient internal;
    private final AccessControlService access;
    private final AuditService audit;

    /**
     * CSV 가져오기 컨트롤러를 초기화한다.
     *
     * @param internal Ingestor 내부 HTTP 프록시 클라이언트
     * @param access   관리자 권한 검증 서비스
     * @param audit    감사 로그 기록 서비스
     */
    public ImportController(InternalApiClient internal, AccessControlService access, AuditService audit) {
        this.internal = internal;
        this.access = access;
        this.audit = audit;
    }

    /** Ingestor에서 현재 CSV 가져오기 진행 상태와 통계를 조회한다(ADMIN 전용). */
    @GetMapping("/csv/status")
    public Map<String, Object> status(@AuthenticationPrincipal AppUserPrincipal user) {
        access.requireAdmin(user);
        return internal.callIngestor(HttpMethod.GET, "/internal/ingestor/import/csv/status", null, Duration.ofSeconds(5));
    }

    /** Ingestor에 비동기 CSV 가져오기 작업을 시작 요청(202 Accepted)하고 감사 로그를 남긴다(ADMIN 전용). */
    @PostMapping("/csv")
    public ResponseEntity<Map<String, Object>> start(@AuthenticationPrincipal AppUserPrincipal user, HttpServletRequest req) {
        access.requireAdmin(user);
        Map<String, Object> res = internal.callIngestor(HttpMethod.POST, "/internal/ingestor/import/csv", Map.of(), Duration.ofSeconds(5));
        audit.record(user, "CSV_IMPORT_START", "", Map.of(), req);
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(res);
    }
}
