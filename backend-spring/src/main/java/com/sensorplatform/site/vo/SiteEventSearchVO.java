package com.sensorplatform.site.vo;

import java.util.Set;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 현장 알림 조회 조건 */
@Getter
@Setter
@NoArgsConstructor
public class SiteEventSearchVO {

    /** 관리자 여부(아니면 macs로 제한) */
    private Boolean isAdmin;

    /** 허용 MAC */
    private Set<String> macs;

    /** 확인된 알림 포함 여부 */
    private Boolean includeAcked;

    /** 최대 건수 */
    private Integer limit;

    /** 단일 MAC 필터(NULL = 전체) */
    private String mac;
}
