package com.sensorplatform.model.vo;

import com.fasterxml.jackson.annotation.JsonIgnore;
import java.util.Date;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 진단모델(ai_model) 행. JSON 컬럼은 *Json(원문)으로 읽고 서비스가 객체로 풀어 채운다 */
@Getter
@Setter
@NoArgsConstructor
public class AiModelVO {

    /** 모델 ID */
    private Long id;

    /** 모델 이름 */
    private String name;

    /** 전용 장치 MAC(공용 모델은 *) */
    private String mac;

    /** 센서 종류 */
    private String sensorType;

    /** 모델 종류(CNN/HOKO) */
    private String modelType;

    /** 모델 파일 키(기본 모델 = default) */
    private String fileKey;

    /** 학습 파라미터 JSON 원문 */
    @JsonIgnore
    private String paramsJson;

    /** 학습 파라미터 */
    private Object params;

    /** 학습 표본 수 */
    private Integer sampleCount;

    /** 정상 점수 최소 */
    private Double scoreMin;

    /** 정상 점수 최대 */
    private Double scoreMax;

    /** 정상 점수 평균 */
    private Double scoreMean;

    /** 이상 판정 임계값 */
    private Double threshold;

    /** 예상 학습 시간(초) */
    private Double trainEstimate;

    /** 학습 소요 시간(초) */
    private Double trainSeconds;

    /** 상태(training/ready/failed/canceled) */
    private String status;

    /** 오류 메시지 */
    private String error;

    /** 만든 사용자 ID */
    private Long createdBy;

    /** 생성 시각 */
    private Date createdAt;

    /** 학습 종료 시각 */
    private Date trainedAt;

    /** 도메인(ultrasonic/vibration) */
    private String sensorDomain;

    /** 모델 구조 */
    private String modelArch;

    /** 전처리 스냅샷 JSON 원문 */
    @JsonIgnore
    private String preprocessConfigJson;

    /** 전처리 스냅샷(풀어 둔 값. 응답에는 AiModelConfigVO만 preprocessConfig로 내보낸다) */
    @JsonIgnore
    private Object preprocessSnapshot;

    /** 학습 결과 메타 JSON 원문 */
    @JsonIgnore
    private String featureMetaJson;

    /** 학습 결과 메타(채널별 임계치 등) */
    private Object featureMeta;

    /** 학습 점수 목록 JSON(학습 완료 기록용) */
    @JsonIgnore
    private String trainScoresJson;

    /** 시스템 기본 공용 모델 여부 */
    private Boolean isDefault;
}
