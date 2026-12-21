package com.sensorplatform.site.vo;

import java.util.Date;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 센서 평면도 배치(sensor_placement) 행 */
@Getter
@Setter
@NoArgsConstructor
public class SensorPlacementVO {

    /** MAC */
    private String mac;

    /** 평면도 ID */
    private Long planId;

    /** 가로 정규화 좌표(0~1) */
    private Double x;

    /** 세로 정규화 좌표(0~1) */
    private Double y;

    /** 갱신 시각 */
    private Date updatedAt;
}
