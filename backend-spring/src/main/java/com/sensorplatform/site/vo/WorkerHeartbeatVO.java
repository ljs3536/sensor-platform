package com.sensorplatform.site.vo;

import java.util.Date;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 백그라운드 작업 생존 신호(worker_heartbeat) 행 */
@Getter
@Setter
@NoArgsConstructor
public class WorkerHeartbeatVO {

    /** 작업 이름 */
    private String name;

    /** 마지막 신호 시각 */
    private Date beatAt;

    /** 작업 주기(초) */
    private Integer intervalS;

    /** 상태 */
    private String status;

    /** 신호를 쓴 프로세스 */
    private String host;

    /** DB 시계 기준 경과 초 */
    private Long ageS;
}
