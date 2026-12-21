package com.sensorplatform.system.vo;

import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 감사 로그 검색 조건 */
@Getter
@Setter
@NoArgsConstructor
public class AuditLogSearchVO {

    /** 사용자 ID */
    private Long userId;

    /** 대상 MAC */
    private String mac;

    /** 이벤트 코드 */
    private String action;

    /** 시작 시각 */
    private String start;

    /** 끝 시각 */
    private String end;

    /** 페이지 크기 */
    private Integer limit;

    /** 시작 위치 */
    private Integer offset;
}
