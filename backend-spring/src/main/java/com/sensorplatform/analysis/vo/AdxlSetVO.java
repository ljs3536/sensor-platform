package com.sensorplatform.analysis.vo;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.Date;
import java.util.List;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** ADXL 3축(X/Y/Z) 수신 세트(set_key 묶음) */
@Getter
@Setter
@NoArgsConstructor
public class AdxlSetVO {

    /** 세트 키 */
    private String setKey;

    /** 세트 번호 */
    private Long setNo;

    /** 첫 패킷 수신 시각 */
    private Date firstAt;

    /** 마지막 패킷 수신 시각 */
    private Date receivedAt;

    /** 패킷 수 */
    private Long packetCount;

    /** 수집 소스 */
    private String source;

    /** 샘플레이트(코드값) */
    private Integer sampleRate;

    /** 샘플 수 */
    private Integer sampleCount;

    /** X축 패킷 ID */
    private Long xId;

    /** Y축 패킷 ID */
    private Long yId;

    /** Z축 패킷 ID */
    private Long zId;

    /** 있는 축의 패킷 ID(X, Y, Z 순) */
    private List<Long> packetIds;

    /** 3축이 모두 있는지 */
    private Boolean complete;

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
