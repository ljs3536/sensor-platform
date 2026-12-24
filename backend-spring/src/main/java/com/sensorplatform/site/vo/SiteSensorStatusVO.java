package com.sensorplatform.site.vo;

import com.fasterxml.jackson.annotation.JsonIgnore;
import java.util.Date;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 현장 현황 센서 1대의 상태(장치·설정·구간·상태·최신 진동·최신 AI 추론) */
@Getter
@Setter
@NoArgsConstructor
public class SiteSensorStatusVO {

    /** MAC */
    private String mac;

    /** 표시 이름 */
    private String displayName;

    /** 설치 위치 */
    private String location;

    /** 표시 여부 */
    private Boolean visible;

    /** 종류별 표시 JSON 원문(DB) */
    @JsonIgnore
    private String kindViewJson;

    /** 종류별 표시 */
    private Object kindView;

    /** 초음파 자동 추론 여부 */
    private Boolean autoInferEnabled;

    /** 초음파 적용 모델 ID */
    private Long activeModelId;

    /** 설치 사진 파일명 */
    private String photoFile;

    /** 확장 메타 JSON 원문(DB) */
    @JsonIgnore
    private String metaJson;

    /** 확장 메타 */
    private Object meta;

    /** 마지막 게이트웨이 */
    private String lastGw;

    /** 마지막 배터리 */
    private String lastBattery;

    /** 마지막 센서 종류 */
    private String lastSensor;

    /** 마지막 접속 AP 신호 세기(apRssi) */
    private String lastRssi;

    /** 마지막 접속 AP SSID(apSsid) */
    private String lastSsid;

    /** 최신 패킷의 센서 펌웨어 리비전(Rev) */
    private String lastRev;

    /** 마지막 수신 시각 */
    private Date lastAt;

    /** 최근 센서 설정 JSON 원문(DB) */
    @JsonIgnore
    private String configPayloadJson;

    /** 최근 센서 설정 */
    private Object configPayload;

    /** SRSS 위험 기준(mm/s) */
    private Double limitMmS;

    /** 양호 상한 */
    private Double goodMmS;

    /** 주의 상한 */
    private Double cautionMmS;

    /** 종합 상태(판정 전이면 lost) */
    private String state;

    /** 연결 상태(ok/lost/stopped 정지됨/none 수신 이력 없음/pending 판정 전) */
    private String link;

    /** 경보 상태 */
    private String alarm;

    /** AI 상태(없으면 na) */
    private String aiState;

    /** 현재 상태 시작 시각 */
    private Date since;

    /** 최신 시간 버킷 SRSS(mm/s) */
    private Double vibeSrssMms;

    /** 최신 진동 센서 종류 */
    private String vibeSensorType;

    /** 최신 진동 시간 버킷 */
    private Date vibeHour;

    /** 최신 초음파 자동 추론 점수 */
    private Double aiScore;

    /** 임계값 */
    private Double aiThreshold;

    /** 이상 여부 */
    private Boolean aiAnomaly;

    /** 추론 시각 */
    private Date aiAt;

    /** 모델 이름 */
    private String aiModelName;

    /** 최신 진동 자동 추론 점수 */
    private Double vibAiScore;

    /** 임계값 */
    private Double vibAiThreshold;

    /** 이상 여부 */
    private Boolean vibAiAnomaly;

    /** 추론 시각 */
    private Date vibAiAt;

    /** 진동 추론 상세 JSON 원문(DB) */
    @JsonIgnore
    private String vibAiDetailJson;

    /** 진동 추론 상세 */
    private Object vibAiDetail;

    /** 모델 이름 */
    private String vibAiModelName;
}
