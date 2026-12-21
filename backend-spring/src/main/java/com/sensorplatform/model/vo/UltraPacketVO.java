package com.sensorplatform.model.vo;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.Date;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 초음파 패킷과 최신 추론 결과 */
@Getter
@Setter
@NoArgsConstructor
public class UltraPacketVO {

    /** 패킷 ID */
    private Long id;

    /** 수신 시각 */
    private Date receivedAt;

    /** 최신 자동 추론 점수 */
    private Double score;

    /** 임계값 */
    private Double threshold;

    /** 이상 여부 */
    private Boolean anomaly;

    /** 추론 시각 */
    private Date inferAt;

    /** 모델 이름 */
    private String modelName;

    /** 통계 제외 여부(1/0) */
    private Integer excluded;

    /** 지정 모델 수동 추론 점수 */
    private Double tScore;

    /** 지정 모델 임계값 */
    private Double tThreshold;

    /** 지정 모델 이상 여부 */
    private Boolean tAnomaly;

    /** 지정 모델 수동 추론 시각 */
    private Date tAt;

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
}
