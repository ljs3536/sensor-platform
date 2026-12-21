package com.sensorplatform.model.dto;

import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 학습 시작 요청. 숫자·목록은 기존 오류 메시지를 유지하려고 원형(Object)으로 받아 검사한다 */
@Getter
@Setter
@NoArgsConstructor
public class ModelTrainRequest {

    /** 모델 이름(1~60자) */
    private String name;

    /** 대상 장치 MAC */
    private String mac;

    /** PIEZO/ADXL이면 진동, 그 외 초음파 */
    private String sensorType;

    /** 초음파·PIEZO 패킷 ID 목록 */
    private Object packetIds;

    /** ADXL 세트 키 목록 */
    private Object setKeys;

    /** protonet(기본)/hoko */
    private String algorithm;

    /** 하이퍼파라미터 객체(없으면 아래 최상위 값 사용) */
    private Object params;

    /** 학습률 */
    private Object lr;

    /** support 수 */
    private Object support;

    /** query 수 */
    private Object query;

    /** 필터 수 */
    private Object filters;

    /** 에폭 */
    private Object epochs;

    /** 배치 크기(HOKO) */
    private Object batchSize;
}
