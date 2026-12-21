package com.sensorplatform.system.vo;

import java.util.Date;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 감사 로그(audit_log) 행 */
@Getter
@Setter
@NoArgsConstructor
public class AuditLogVO {

    /** 로그 ID */
    private Long id;

    /** 사용자 ID */
    private Long userId;

    /** 계정명 */
    private String username;

    /** 이벤트 코드 */
    private String action;

    /** 대상 MAC */
    private String targetMac;

    /** 상세(JSON 객체, 파싱 실패 시 원문) */
    private Object detail;

    /** 클라이언트 IP */
    private String ipAddr;

    /** 기록 시각 */
    private Date createdAt;
}
