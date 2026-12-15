package com.sensorplatform.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sensorplatform.mapper.SystemMapper;
import com.sensorplatform.security.AppUserPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/** 감사 로그(audit_log) 기록 서비스. 다중 MAC 작업은 target_mac='' + detail.macs[] 규칙 준수. */
@Service
public class AuditService {

    private static final Logger log = LoggerFactory.getLogger(AuditService.class);

    private final SystemMapper systemMapper;
    private final ObjectMapper objectMapper;

    public AuditService(SystemMapper systemMapper, ObjectMapper objectMapper) {
        this.systemMapper = systemMapper;
        this.objectMapper = objectMapper;
    }

    public void record(AppUserPrincipal user, String action, String targetMac, Map<String, Object> detail, HttpServletRequest req) {
        record(
            user != null ? user.getId() : null,
            user != null ? user.getUsername() : "",
            action,
            targetMac,
            detail,
            extractIp(req)
        );
    }

    public void record(Long userId, String username, String action, String targetMac, Map<String, Object> detail, String ipAddr) {
        try {
            String mac = targetMac == null ? "" : targetMac.trim().toUpperCase();
            String json = detail == null ? "{}" : objectMapper.writeValueAsString(detail);
            systemMapper.insertAuditLog(
                userId,
                username == null ? "" : username,
                action,
                mac.length() > 32 ? mac.substring(0, 32) : mac,
                json,
                ipAddr == null ? "" : ipAddr
            );
        } catch (Exception ex) {
            log.warn("Failed to write audit_log (action={}): {}", action, ex.getMessage());
        }
    }

    public static String extractIp(HttpServletRequest req) {
        if (req == null) return "";
        String xff = req.getHeader("X-Forwarded-For");
        if (xff != null && !xff.isBlank()) {
            return xff.split(",")[0].trim();
        }
        return req.getRemoteAddr() == null ? "" : req.getRemoteAddr();
    }
}
