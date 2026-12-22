package com.sensorplatform.analysis.dto;

import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 진동·초음파 계산 요청. 형식 오류를 기존 메시지로 알리려고 목록은 원형(Object)으로 받아 서비스에서 검사한다 */
@Getter
@Setter
@NoArgsConstructor
public class AnalysisRequest {

    /** 지금 세트(또는 패킷)의 ID 목록 */
    private Object packetIds;

    /** 화면 목록 순서의 세트 묶음(진동) */
    private Object groups;

    /** 계산 옵션(진동, 객체가 아니면 무시) */
    private Object options;

    /** 계산 모드(진동) */
    private Object mode;

    /** 지금 묶음 번호(진동, 숫자가 아니면 0) */
    private Object index;

    /** 이번 계산에만 쓸 임시 dB 보정(초음파, 없으면 저장된 공식 기준) */
    private Object config;
}
