package com.sensorplatform.model.vo;

import com.fasterxml.jackson.annotation.JsonIgnore;
import java.util.Date;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 모델 학습에 쓰인 패킷 */
@Getter
@Setter
@NoArgsConstructor
public class ModelPacketVO {

    /** 패킷 ID */
    private Long packetId;

    /** 수신 시각 */
    private Date receivedAt;

    /** MAC */
    private String mac;

    /** ADXL 세트 키(학습 패킷 등록용, 그 외 NULL) */
    @JsonIgnore
    private String setKey;

    /** 축 */
    @JsonIgnore
    private String axis;
}
