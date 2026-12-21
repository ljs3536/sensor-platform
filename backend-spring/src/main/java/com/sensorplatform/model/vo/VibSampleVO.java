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

    /** 수동 테스트 점수(배율) */
    private Double tScore;

    /** 수동 테스트 임계값 */
    private Double tThreshold;

    /** 수동 테스트 이상 여부 */
    private Boolean tAnomaly;

    /** 수동 테스트 시각 */
    private Date tAt;

    /** 수동 테스트 채널별 설명 */
    private Object tDetail;

    /** 수동 테스트 채널별 설명 JSON 원문(DB) */
    @JsonIgnore
    private String tDetailRaw;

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

    @JsonProperty("tScore")
    public Double getTScore() {
        return tScore;
    }

    @JsonProperty("tScore")
    public void setTScore(Double tScore) {
        this.tScore = tScore;
    }

    @JsonProperty("tThreshold")
    public Double getTThreshold() {
        return tThreshold;
    }

    @JsonProperty("tThreshold")
    public void setTThreshold(Double tThreshold) {
        this.tThreshold = tThreshold;
    }

    @JsonProperty("tAnomaly")
    public Boolean getTAnomaly() {
        return tAnomaly;
    }

    @JsonProperty("tAnomaly")
    public void setTAnomaly(Boolean tAnomaly) {
        this.tAnomaly = tAnomaly;
    }

    @JsonProperty("tAt")
    public Date getTAt() {
        return tAt;
    }

    @JsonProperty("tAt")
    public void setTAt(Date tAt) {
        this.tAt = tAt;
    }

    @JsonProperty("tDetail")
    public Object getTDetail() {
        return tDetail;
    }

    @JsonProperty("tDetail")
    public void setTDetail(Object tDetail) {
        this.tDetail = tDetail;
    }
}
