package com.sensorplatform.model.vo;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.Date;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 진동 표본(PIEZO 패킷 1건 또는 ADXL 3축 세트)과 최신 자동 추론 결과 */
@Getter
@Setter
@NoArgsConstructor
public class VibSampleVO {

    /** 표본 키(ADXL 세트 키 / PIEZO 패킷 ID) */
    private String sampleKey;

    /** ADXL 세트 키 */
    private String setKey;

    /** 수신 시각 */
    private Date receivedAt;

    /** 대표 패킷 ID */
    private Long packetId;

    /** X축 패킷 ID */
    private Long xId;

    /** Y축 패킷 ID */
    private Long yId;

    /** Z축 패킷 ID */
    private Long zId;

    /** 샘플레이트 */
    private Integer sampleRate;

    /** 샘플 수 */
    private Integer sampleCount;

    /** 통계 제외 여부(1/0) */
    private Integer excluded;

    /** 점수 */
    private Double score;

    /** 임계값 */
    private Double threshold;

    /** 이상 여부 */
    private Boolean anomaly;

    /** 추론 시각 */
    private Date inferAt;

    /** 채널별 설명 JSON 원문(DB) */
    @JsonIgnore
    private String detailRaw;

    /** 채널별 설명 */
    private Object detailJson;

    /** 모델 이름 */
    private String modelName;

    @JsonProperty("xId")
    public Long getXId() {
        return xId;
    }

    @JsonProperty("xId")
    public void setXId(Long xId) {
        this.xId = xId;
    }

    @JsonProperty("yId")
    public Long getYId() {
        return yId;
    }

    @JsonProperty("yId")
    public void setYId(Long yId) {
        this.yId = yId;
    }

    @JsonProperty("zId")
    public Long getZId() {
        return zId;
    }

    @JsonProperty("zId")
    public void setZId(Long zId) {
        this.zId = zId;
    }
}
