package com.sensorplatform.system.vo;

import java.util.List;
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

    /** 범위 제한 여부(ADMIN이 아닌 조회자). 참이면 아래 사용자·MAC 중 하나에 걸리는 기록만 */
    private boolean scoped;

    /** 범위 안 사용자 ID */
    private List<Long> scopeUserIds;

    /** 범위 안 MAC */
    private List<String> scopeMacs;
}
