package com.sensorplatform.stats.vo;

import com.fasterxml.jackson.annotation.JsonIgnore;
import java.util.Date;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 진동 통계 계산 기준({@code stat_profile}) */
@Getter
@Setter
@NoArgsConstructor
public class StatProfileVO {

    /** 기준 번호 */
    private Long id;

    /** 계산 설정(DB의 JSON 문자열) */
    @JsonIgnore
    private String settingsJson;

    /** 계산 설정 */
    private Object settings;

    /** 메모 */
    private String note;

    /** 등록 시각 */
    private Date createdAt;

    /** 설정 요약 문구 */
    private String summary;

    /** 현재 사용 중인 기준인지 */
    private Boolean active;
}
