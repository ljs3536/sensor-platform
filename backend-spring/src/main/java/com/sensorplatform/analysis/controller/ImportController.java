package com.sensorplatform.analysis.controller;

import com.sensorplatform.analysis.service.CsvImportService;
import com.sensorplatform.common.security.AppUserPrincipal;
import com.sensorplatform.system.service.AuditService;
import com.sensorplatform.user.service.AccessControlService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 누적 CSV({@code source='csv'}) 파일 DB 일괄 가져오기 프록시 컨트롤러({@code /api/import}).
 *
 * 데이터 관리 권한({@code admin.data})이 필요하며, 실제 파일 파싱 및 DB 쓰기는 단일 쓰기 큐를 보유한 {@code sensor-ingestor}로 위임한다.
 */
@RestController
@RequestMapping("/api/import")
public class ImportController {

    private final CsvImportService csvImportService;
    private final AccessControlService access;
    private final AuditService audit;

    public ImportController(CsvImportService csvImportService, AccessControlService access, AuditService audit) {
        this.csvImportService = csvImportService;
        this.access = access;
        this.audit = audit;
    }

    /** Ingestor의 CSV 가져오기 진행 상태(데이터 관리 권한). ingestor 응답을 그대로 중계한다. */
    @GetMapping("/csv/status")
    public Map<String, Object> status(@AuthenticationPrincipal AppUserPrincipal user) {
        access.requirePage(user, "admin.data");
        return csvImportService.status();
    }

    /** Ingestor에 비동기 CSV 가져오기를 시작 요청(202 Accepted)하고 감사 로그를 남긴다(데이터 관리 권한). */
    @PostMapping("/csv")
    public ResponseEntity<Map<String, Object>> start(@AuthenticationPrincipal AppUserPrincipal user, HttpServletRequest req) {
        access.requirePage(user, "admin.data");
        Map<String, Object> res = csvImportService.start();
        audit.record(user, "CSV_IMPORT_START", "", Map.of(), req);
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(res);
    }
}
