package com.sensorplatform.stats.dto;

import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 통계 제외 규칙 등록 요청(센서 이동 초기화는 {@code endAt}·{@code memo}만 쓴다) */
@Getter
@Setter
@NoArgsConstructor
public class StatExclusionRequest {

    /** 제외 단위(range/packet/set, 생략 시 range) */
    private String scope;

    /** 센서 MAC */
    private String mac;

    /** 기간 시작 */
    private String startAt;

    /** 기간 끝(미포함) */
    private String endAt;

    /** 대상 패킷 ID */
    private Object packetId;

    /** 대상 ADXL 세트 키 */
    private String setKey;

    /** 사유(생략 시 anomaly) */
    private String reason;

    /** 메모(255자 이하) */
    private String memo;
}
