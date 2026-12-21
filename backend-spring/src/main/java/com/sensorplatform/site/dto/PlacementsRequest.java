package com.sensorplatform.site.dto;

import java.util.List;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 센서 배치 일괄 저장 요청 */
@Getter
@Setter
@NoArgsConstructor
public class PlacementsRequest {

    /** 배치 목록 */
    private List<PlacementItem> placements;

    /** 센서 1대의 평면도 배치(정규화 좌표 0~1) */
    @Getter
    @Setter
    @NoArgsConstructor
    public static class PlacementItem {

        /** MAC */
        private String mac;

        /** 평면도 ID */
        private Long planId;

        /** 가로 좌표 */
        private Double x;

        /** 세로 좌표 */
        private Double y;
    }
}
