package com.sensorplatform.system.controller;

import com.sensorplatform.common.dto.OkResponse;
import com.sensorplatform.common.error.ApiException;
import com.sensorplatform.common.security.AppUserPrincipal;
import com.sensorplatform.system.dto.RetentionSetting;
import com.sensorplatform.system.service.AuditService;
import com.sensorplatform.system.service.SettingStore;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 전역 시스템 설정(데이터 보관 기간 등) 관리 REST API 컨트롤러({@code /api/settings}, 데이터 관리 권한 {@code admin.data}, 인터셉터에서 검사).
 */
@RestController
@RequestMapping("/api/settings")
public class SettingsController {

    private final SettingStore settings;
    private final AuditService auditService;

    /**
     * 시스템 설정 컨트롤러를 초기화한다.
     *
     * @param settings     {@code app_setting} 저장소 서비스
     * @param auditService 감사 로그 기록 서비스
     */
    public SettingsController(SettingStore settings, AuditService auditService) {
        this.settings = settings;
        this.auditService = auditService;
    }

    /** 원본 센서 데이터 보관 기간({@code retention_days}, 기본 180일, 0=영구 보관)을 조회한다. */
    @GetMapping("/retention")
    public RetentionSetting getRetention() {
        Map<String, Object> saved = settings.getMap("retention_days");
        int days = 180;
        if (saved != null && saved.get("days") instanceof Number n) {
            days = n.intValue();
        }
        RetentionSetting out = new RetentionSetting();
        out.setDays(days);
        return out;
    }

    /** 원본 센서 데이터 보관 기간(0~36,500일)을 검증·저장하고 감사 로그를 남긴다. */
    @PutMapping("/retention")
    public OkResponse updateRetention(
            @AuthenticationPrincipal AppUserPrincipal user,
            @RequestBody RetentionSetting body,
            HttpServletRequest req) {
        String raw = body.getDays() == null ? null : String.valueOf(body.getDays());
        if (raw == null) {
            throw ApiException.badRequest("days 값이 필요합니다.");
        }
        int days;
        try {
            days = Integer.parseInt(raw.trim());
        } catch (NumberFormatException ex) {
            throw ApiException.badRequest("days는 0 이상의 정수여야 합니다.");
        }
        if (days < 0 || days > 36500) {
            throw ApiException.badRequest("days는 0~36500 범위여야 합니다(0=영구 보관).");
        }
        settings.put("retention_days", Map.of("days", days));
        auditService.record(user, "RETENTION_UPDATE", "", Map.of("days", days), req);
        return OkResponse.success().with("days", days);
    }
}
