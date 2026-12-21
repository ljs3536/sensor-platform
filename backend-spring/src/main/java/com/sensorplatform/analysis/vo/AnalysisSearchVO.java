package com.sensorplatform.analysis.vo;

import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 데이터 분석 패킷·세트 목록 조회 조건 */
@Getter
@Setter
@NoArgsConstructor
public class AnalysisSearchVO {

    /** MAC */
    private String mac;

    /** 센서 종류 */
    private String sensorType;

    /** 시작 시각(yyyy-MM-dd HH:mm:ss, NULL·빈 값 = 제한 없음) */
    private String startAt;

    /** 끝 시각 */
    private String endAt;

    /** 수집 소스(NULL = 전체, "" = 실시간, csv) */
    private String source;

    /** 세트로 묶기 전에 자를 최근 패킷 수(ADXL) */
    private Integer innerLimit;

    /** 최대 건수 */
    private Integer limit;
}
