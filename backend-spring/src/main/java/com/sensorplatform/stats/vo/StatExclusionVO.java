package com.sensorplatform.stats.vo;

import java.util.Date;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 통계 제외 규칙({@code stat_exclusion}) */
@Getter
@Setter
@NoArgsConstructor
public class StatExclusionVO {

    /** 규칙 번호 */
    private Long id;

    /** 센서 MAC */
    private String mac;

    /** 제외 단위(range 기간 / packet 단건 / set ADXL 세트) */
    private String scope;

    /** 기간 시작(NULL = 처음부터) */
    private Date startAt;

    /** 기간 끝(미포함, NULL = 이후 계속) */
    private Date endAt;

    /** 대상 패킷(단건) */
    private Long packetId;

    /** 대상 ADXL 세트 키 */
    private String setKey;

    /** 사유(anomaly/maintenance/relocated/other) */
    private String reason;

    /** 메모 */
    private String memo;

    /** 등록자 ID */
    private Long createdBy;

    /** 등록자 계정명 */
    private String createdByName;

    /** 등록 시각 */
    private Date createdAt;

    /** 장치 표시 이름 */
    private String displayName;
}
