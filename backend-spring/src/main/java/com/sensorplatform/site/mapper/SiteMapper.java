package com.sensorplatform.site.mapper;

import com.sensorplatform.site.vo.FloorPlanVO;
import com.sensorplatform.site.vo.SensorPlacementVO;
import com.sensorplatform.site.vo.SiteEventSearchVO;
import com.sensorplatform.site.vo.SiteEventVO;
import com.sensorplatform.site.vo.SiteSensorStatusVO;
import com.sensorplatform.site.vo.WorkerHeartbeatVO;
import java.util.Collection;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/**
 * 현장 평면도({@code floor_plan}), 센서 배치({@code sensor_placement}), 현장 상태({@code site_state}),
 * 알림 이벤트({@code site_event})를 조회·관리하는 MyBatis 매퍼.
 * <p>
 * SQL 정의는 {@code mapper/site/SiteMapper.xml}에 위치한다.
 */
@Mapper
public interface SiteMapper {

    /** 비관리자의 평면도 접근 검증을 위해 해당 평면도에 허용 MAC이 몇 개 배치되어 있는지 조회한다. */
    int countPlanAccess(@Param("planId") long planId, @Param("macs") Collection<String> macs);

    /** 관리자용 전체 평면도 목록을 정렬 순으로 조회한다. */
    List<FloorPlanVO> selectAllPlans();

    /** 허용 MAC이 1개 이상 배치된 평면도 목록만 필터링해 조회한다. */
    List<FloorPlanVO> selectPlansByMacs(@Param("macs") Collection<String> macs);

    /** 관리자용 전체 센서 평면도 배치 좌표를 조회한다. */
    List<SensorPlacementVO> selectAllPlacements();

    /** 허용 MAC 집합에 해당하는 센서 배치 좌표만 조회한다. */
    List<SensorPlacementVO> selectPlacementsByMacs(@Param("macs") Collection<String> macs);

    /**
     * 백그라운드 작업 생존 신호({@code worker_heartbeat}) 1행과 DB 시계 기준 경과 초({@code ageS})를 조회한다.
     * 없으면 {@code null}.
     */
    WorkerHeartbeatVO selectWorkerHeartbeat(@Param("name") String name);

    /** 현장 현황 화면에 표시할 장치별 실시간 상태·임계값·설치 메타·최근 설정을 조회한다. */
    List<SiteSensorStatusVO> selectSiteStatusSensors(
            @Param("isAdmin") boolean isAdmin,
            @Param("macs") Collection<String> macs);

    /** 권한 스코프 및 확인 여부에 따라 현장 알림 이벤트 목록을 최신순으로 조회한다. */
    List<SiteEventVO> selectSiteEvents(SiteEventSearchVO search);

    /** 미확인 알림을 일괄 또는 선택 ID 기준으로 확인(ack) 처리한다. */
    int ackSiteEvents(
            @Param("ackedBy") long ackedBy,
            @Param("note") String note,
            @Param("isAdmin") boolean isAdmin,
            @Param("macs") Collection<String> macs,
            @Param("all") boolean all,
            @Param("ids") Collection<Long> ids);

    /** 새 평면도 메타데이터 행을 등록한다(생성 ID는 {@code plan.id}에 주입). */
    int insertFloorPlan(FloorPlanVO plan);

    /** 평면도 이미지 파일명과 원본 픽셀 크기(width/height)를 갱신한다. */
    int updateFloorPlanFile(
            @Param("id") long id,
            @Param("file") String file,
            @Param("width") Integer width,
            @Param("height") Integer height);

    /** 평면도 ID에 연결된 이미지 파일명을 조회한다. */
    String findFloorPlanFile(@Param("id") long id);

    /** 평면도 ID 존재 건수를 조회한다. */
    int countFloorPlanById(@Param("id") long id);

    /** 평면도 이름을 변경한다. */
    int updateFloorPlanName(@Param("id") long id, @Param("name") String name);

    /** 평면도 표시 정렬 순서를 변경한다. */
    int updateFloorPlanSortOrder(@Param("id") long id, @Param("sortOrder") int sortOrder);

    /** 평면도 행을 삭제한다(연결 배치는 FK CASCADE). */
    int deleteFloorPlan(@Param("id") long id);

    /** 전체 평면도 센서 배치를 일괄 교체하기 전에 기존 배치를 모두 삭제한다. */
    int deleteAllPlacements();

    /** 단일 센서의 평면도 정규화 좌표(x, y)를 등록한다. */
    int insertPlacement(
            @Param("mac") String mac,
            @Param("planId") long planId,
            @Param("x") double x,
            @Param("y") double y);
}
