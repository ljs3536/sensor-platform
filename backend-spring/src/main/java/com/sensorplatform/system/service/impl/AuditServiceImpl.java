package com.sensorplatform.system.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sensorplatform.common.security.AppUserPrincipal;
import com.sensorplatform.system.dto.AuditLogPageResponse;
import com.sensorplatform.system.mapper.SystemMapper;
import com.sensorplatform.system.service.AuditService;
import com.sensorplatform.system.vo.AuditLogSearchVO;
import com.sensorplatform.system.vo.AuditLogVO;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/** {@link AuditService} 구현. */
@Service("auditService")
public class AuditServiceImpl implements AuditService {

    private static final Logger log = LoggerFactory.getLogger(AuditServiceImpl.class);

    private final SystemMapper systemMapper;
    private final ObjectMapper objectMapper;

    /**
     * 감사 로그 서비스를 초기화한다.
     *
     * @param systemMapper {@code audit_log} INSERT 매퍼
     * @param objectMapper 상세 JSON 직렬화용 매퍼
     */
    public AuditServiceImpl(SystemMapper systemMapper, ObjectMapper objectMapper) {
        this.systemMapper = systemMapper;
        this.objectMapper = objectMapper;
    }

    /**
     * 인증 사용자 주체와 HTTP 요청에서 사용자·IP 정보를 추출해 감사 로그를 기록한다.
     *
     * @param user      인증 사용자(익명/실패 시 {@code null} 허용)
     * @param action    감사 이벤트 코드(예: {@code LOGIN_SUCCESS}, {@code DEVICE_UPDATE})
     * @param targetMac 단일 대상 MAC(다중 MAC 또는 전역 작업이면 {@code null} 또는 빈 문자열)
     * @param detail    JSON으로 저장할 상세 부가 정보
     * @param req       클라이언트 IP 추출용 HTTP 요청
     */
    @Override
    public void record(AppUserPrincipal user, String action, String targetMac, Map<String, Object> detail, HttpServletRequest req) {
        record(
            user != null ? user.getId() : null,
            user != null ? user.getUsername() : "",
            action,
            targetMac,
            detail,
            AuditService.extractIp(req)
        );
    }

    /**
     * 명시적 사용자 ID·계정명·IP로 감사 로그 1건을 기록한다.
     * <p>
     * 감사 로그 기록 실패가 본 비즈니스 요청을 실패시키지 않도록 예외는 경고 로그만 남기고 삼킨다.
     *
     * @param userId    사용자 ID(선택)
     * @param username  계정명
     * @param action    감사 이벤트 코드
     * @param targetMac 대상 MAC(최대 32자 절단)
     * @param detail    JSON 상세 맵
     * @param ipAddr    클라이언트 IP 주소
     */
    @Override
    public void record(Long userId, String username, String action, String targetMac, Map<String, Object> detail, String ipAddr) {
        try {
            String mac = targetMac == null ? "" : targetMac.trim().toUpperCase();
            String json = detail == null ? "{}" : objectMapper.writeValueAsString(detail);
            AuditLogVO row = new AuditLogVO();
            row.setUserId(userId);
            row.setUsername(username == null ? "" : username);
            row.setAction(action);
            row.setTargetMac(mac.length() > 32 ? mac.substring(0, 32) : mac);
            row.setDetail(json);
            row.setIpAddr(ipAddr == null ? "" : ipAddr);
            systemMapper.insertAuditLog(row);
        } catch (Exception ex) {
            // 감사 로그 DB 오류가 핵심 API 응답을 깨뜨리지 않도록 경고만 기록한다.
            log.warn("Failed to write audit_log (action={}): {}", action, ex.getMessage());
        }
    }

    @Override
    public AuditLogPageResponse listAuditLogs(AuditLogSearchVO search, int page) {
        AuditLogPageResponse out = new AuditLogPageResponse();
        out.setTotal(systemMapper.countAuditLogs(search));
        List<AuditLogVO> rows = systemMapper.selectAuditLogs(search);
        for (AuditLogVO r : rows) {
            if (r.getDetail() instanceof String s) {
                try {
                    r.setDetail(objectMapper.readValue(s, Map.class));
                } catch (Exception ignored) {
                    // 객체 JSON이 아니면 원문 유지
                }
            }
        }
        out.setItems(rows);
        out.setPage(page);
        out.setSize(search.getLimit());
        return out;
    }
}
