package com.sensorplatform.site.vo;

import java.util.Date;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 현장 상태 변화 알림(site_state_history) 행 */
@Getter
@Setter
@NoArgsConstructor
public class SiteEventVO {

    /** 알림 ID */
    private Long id;

    /** MAC */
    private String mac;

    /** 표시 이름 */
    private String displayName;

    /** 이전 상태 */
    private String prevState;

    /** 새 상태 */
    private String state;

    /** 연결 상태 */
    private String link;

    /** 경보 상태 */
    private String alarm;

    /** AI 상태 */
    private String ai;

    /** 변화 시각 */
    private Date changedAt;

    /** 확인 시각 */
    private Date ackedAt;

    /** 확인한 사용자 ID */
    private Long ackedBy;

    /** 조치 메모 */
    private String ackNote;
}
