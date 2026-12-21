package com.sensorplatform.user.vo;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.Date;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 센서 그룹(sensor_group) 행. 장치 수·사용자 수 포함 */
@Getter
@Setter
@NoArgsConstructor
public class SensorGroupVO {

    /** 그룹 ID */
    private Long id;

    /** 상위 그룹 ID */
    private Long parentId;

    /** 그룹 이름 */
    private String name;

    /** 설명 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String description;

    /** 생성 시각 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Date createdAt;

    /** 직접 배정된 장치 수 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Long deviceCount;

    /** 배정된 사용자 수 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Long userCount;

    /** 배정된 사용자 ID(사용자별 그룹 묶기용) */
    @JsonIgnore
    private Long userId;
}
