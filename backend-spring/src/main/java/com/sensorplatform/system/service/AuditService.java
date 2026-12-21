package com.sensorplatform.system.service;

import com.sensorplatform.common.security.AppUserPrincipal;
import com.sensorplatform.system.dto.AuditLogPageResponse;
import com.sensorplatform.system.vo.AuditLogSearchVO;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;

/**
 * 감사 로그({@code audit_log}) 기록 서비스.
 * <p>
 * 인증, 사용자·역할·장치 변경, 센서 설정/명령, AI 학습·삭제 등 주요 변경 작업을 DB에 비차단 방식으로 기록하며,
 * 다중 MAC 대상 작업은 {@code target_mac=''} 및 {@code detail.macs[]} 규칙을 따른다.
 */
public interface AuditService {


    /**
     * 인증 사용자 주체와 HTTP 요청에서 사용자·IP 정보를 추출해 감사 로그를 기록한다.
     *
     * @param user      인증 사용자(익명/실패 시 {@code null} 허용)
     * @param action    감사 이벤트 코드(예: {@code LOGIN_SUCCESS}, {@code DEVICE_UPDATE})
     * @param targetMac 단일 대상 MAC(다중 MAC 또는 전역 작업이면 {@code null} 또는 빈 문자열)
     * @param detail    JSON으로 저장할 상세 부가 정보
     * @param req       클라이언트 IP 추출용 HTTP 요청
     */
    void record(AppUserPrincipal user, String action, String targetMac, Map<String, Object> detail, HttpServletRequest req);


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
    void record(Long userId, String username, String action, String targetMac, Map<String, Object> detail, String ipAddr);


    /**
     * 리버스 프록시 헤더({@code X-Forwarded-For})의 첫 번째 클라이언트 IP를 우선 추출하고, 없으면 {@code remoteAddr}을 반환한다.
     *
     * @param req HTTP 요청
     * @return 클라이언트 IP 문자열
     */
    public static String extractIp(HttpServletRequest req) {
        if (req == null) return "";
        String xff = req.getHeader("X-Forwarded-For");
        if (xff != null && !xff.isBlank()) {
            return xff.split(",")[0].trim();
        }
        return req.getRemoteAddr() == null ? "" : req.getRemoteAddr();
    }

    /**
     * 감사 로그를 검색 조건과 페이지(0부터)로 조회한다. 상세(detail)는 JSON 객체로 풀어 준다.
     *
     * @param search 검색 조건(limit·offset 포함)
     * @param page   응답에 표시할 페이지 번호(0부터)
     */
    AuditLogPageResponse listAuditLogs(AuditLogSearchVO search, int page);
}
