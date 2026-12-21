package com.sensorplatform.site.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.sensorplatform.site.vo.SiteSensorStatusVO;
import java.util.List;
import java.util.Map;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 현장 현황(수신기 배지·센서 상태·집계·감시 작업 상태) */
@Getter
@Setter
@NoArgsConstructor
public class SiteStatusResponse {

    /** 수신기 배지 */
    private ReceiverBadge receiver;

    /** 센서별 상태 */
    private List<SiteSensorStatusVO> sensors;

    /** 집계 */
    private SiteCounts counts;

    /** 감시 작업 상태 */
    private WatcherHealth watcherHealth;

    /** MQTT 수신기 상태 배지 */
    @Getter
    @Setter
    @NoArgsConstructor
    public static class ReceiverBadge {

        /** MQTT 연결 여부 */
        private Boolean connected;

        /** 수신 활성 여부 */
        private Boolean active;

        /** 수신기 DB 연결 여부 */
        private Boolean dbOk;
    }

    /** 현장 현황 집계(센서가 없으면 total만) */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @Getter
    @Setter
    @NoArgsConstructor
    public static class SiteCounts {

        /** 전체 센서 수 */
        private Integer total;

        /** 상태별 센서 수 */
        private Map<String, Integer> state;
    }

    /** 현장 상태 감시 작업 생존 여부 */
    @Getter
    @Setter
    @NoArgsConstructor
    public static class WatcherHealth {

        /** 마지막 신호가 기준 시간 이내인지 */
        private Boolean alive;

        /** ok · starting · receiver_down · error · unknown */
        private String status;

        /** 마지막 신호 시각 */
        private String lastCheckedAt;

        /** 경과 초 */
        private Long staleSeconds;

        /** 작업 주기(초) */
        private Long intervalSeconds;

        /** 중단 판정 기준(초) */
        private Long thresholdSeconds;
    }
}
