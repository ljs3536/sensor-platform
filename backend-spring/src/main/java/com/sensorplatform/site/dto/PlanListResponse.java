package com.sensorplatform.site.dto;

import com.sensorplatform.site.vo.FloorPlanVO;
import com.sensorplatform.site.vo.SensorPlacementVO;
import java.util.List;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 평면도 목록과 센서 배치 */
@Getter
@Setter
@NoArgsConstructor
public class PlanListResponse {

    /** 평면도 */
    private List<FloorPlanVO> plans;

    /** 센서 배치 */
    private List<SensorPlacementVO> placements;
}
