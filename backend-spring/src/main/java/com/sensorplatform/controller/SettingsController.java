package com.sensorplatform.controller;

import com.sensorplatform.error.ApiException;
import com.sensorplatform.security.AppUserPrincipal;
import com.sensorplatform.service.AuditService;
import com.sensorplatform.service.SettingStore;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/settings")
public class SettingsController {

    private final SettingStore settings;
    private final AuditService auditService;

    public SettingsController(SettingStore settings, AuditService auditService) {
        this.settings = settings;
        this.auditService = auditService;
    }

    @GetMapping("/retention")
    public Map<String, Object> getRetention() {
        Map<String, Object> saved = settings.getMap("retention_days");
        int days = 180;
        if (saved != null && saved.get("days") instanceof Number n) {
            days = n.intValue();
        }
        return Map.of("days", days);
    }

    @PutMapping("/retention")
    public Map<String, Object> updateRetention(
            @AuthenticationPrincipal AppUserPrincipal user,
            @RequestBody Map<String, Object> body,
            HttpServletRequest req) {
        Object raw = body.get("days");
        if (raw == null) {
            throw ApiException.badRequest("days 값이 필요합니다.");
        }
        int days;
        try {
            days = Integer.parseInt(String.valueOf(raw).trim());
        } catch (NumberFormatException ex) {
            throw ApiException.badRequest("days는 0 이상의 정수여야 합니다.");
        }
        if (days < 0 || days > 36500) {
            throw ApiException.badRequest("days는 0~36500 범위여야 합니다(0=영구 보관).");
        }
        settings.put("retention_days", Map.of("days", days));
        auditService.record(user, "RETENTION_UPDATE", "", Map.of("days", days), req);
        return Map.of("ok", true, "days", days);
    }
}
