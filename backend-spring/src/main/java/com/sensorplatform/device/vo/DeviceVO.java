package com.sensorplatform.device.vo;

import com.fasterxml.jackson.annotation.JsonIgnore;
import java.util.Date;
import java.util.Map;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 장치(device) 목록 행: 프로필·마지막 수신·SRSS 구간·모델 지정·통계 제외 요약 */
@Getter
@Setter
@NoArgsConstructor
public class DeviceVO {

    /** MAC */
    private String mac;

    /** 표시 이름 */
    private String displayName;

    /** 설치 위치 */
    private String location;

    /** 현황·통계 표시 여부 */
    private Boolean visible;

    /** 종류별 표시 JSON 원문(DB) */
    @JsonIgnore
    private String kindViewJson;

    /** 종류별 표시 {"PIEZO":true,...} */
    private Object kindView;

    /** 초음파 자동 추론 여부 */
    private Boolean autoInferEnabled;

    /** 초음파 적용 모델 ID(NULL = 기본 모델) */
    private Long activeModelId;

    /** 초음파 적용 모델 이름 */
    private String activeModelName;

    /** 설치 사진 파일명 */
    private String photoFile;

    /** 확장 메타 JSON 원문(DB) */
    @JsonIgnore
    private String metaJson;

    /** 확장 메타(정격 RPM 등) */
    private Object meta;

    /** PIEZO 진동 모델 요약 "모델ID|자동추론|모델명"(DB) */
    @JsonIgnore
    private String vibPiezo;

    /** ADXL 진동 모델 요약(DB) */
    @JsonIgnore
    private String vibAdxl;

    /** 진동 모델 지정 {PIEZO: {...}, ADXL: {...}} */
    private Map<String, VibActiveModelVO> vibModels;

    /** 마지막 게이트웨이 */
    private String lastGw;

    /** 마지막 배터리 */
    private String lastBattery;

    /** 마지막 센서 종류 */
    private String lastSensor;

    /** 마지막 RSSI */
    private String lastRssi;

    /** 마지막 SSID */
    private String lastSsid;

    /** 마지막 수신 시각 */
    private Date lastAt;

    /** SRSS 위험 기준(mm/s) */
    private Double limitMmS;

    /** 양호 상한 */
    private Double goodMmS;

    /** 주의 상한 */
    private Double cautionMmS;

    /** 통계 제외 규칙 수 */
    private Long exclusionCount;

    /** 마지막 센서 이동 초기화 시각 */
    private Date relocatedAt;
}
