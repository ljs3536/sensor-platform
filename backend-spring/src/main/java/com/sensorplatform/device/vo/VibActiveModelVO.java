package com.sensorplatform.device.vo;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.Date;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 장치·센서 종류별 진동 모델 지정(device_active_model) */
@Getter
@Setter
@NoArgsConstructor
public class VibActiveModelVO {

    /** PIEZO / ADXL */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String sensorType;

    /** 모델 ID */
    private Long modelId;

    /** 자동 추론 여부 */
    private Boolean autoInferEnabled;

    /** 모델 이름 */
    private String modelName;

    /** 모델 상태 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String status;

    /** 모델 임계치 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Double threshold;

    /** 지정 시각 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Date updatedAt;
}
