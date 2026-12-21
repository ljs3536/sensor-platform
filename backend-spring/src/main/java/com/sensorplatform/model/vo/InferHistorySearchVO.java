package com.sensorplatform.model.vo;

import java.util.Set;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 추론 이력 조회 조건 */
@Getter
@Setter
@NoArgsConstructor
public class InferHistorySearchVO {

    /** MAC(빈 값 = 권한 범위 전체) */
    private String mac;

    /** 관리자 여부 */
    private Boolean isAdmin;

    /** 허용 MAC */
    private Set<String> allowedMacs;

    /** 모델 ID(0 = 전체) */
    private Long modelId;

    /** 도메인 */
    private String domain;

    /** auto/manual */
    private String source;

    /** 시작 시각 */
    private String startAt;

    /** 끝 시각 */
    private String endAt;

    /** 이상 여부 필터 */
    private Boolean anomaly;

    /** 최대 건수 */
    private Integer limit;

    /** 시작 위치 */
    private Long offset;
}
