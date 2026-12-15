package com.sensorplatform.mapper;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

@Mapper
public interface SiteMapper {

    int countPlanAccess(@Param("planId") long planId, @Param("macs") Collection<String> macs);

    List<Map<String, Object>> selectAllPlans();

    List<Map<String, Object>> selectPlansByMacs(@Param("macs") Collection<String> macs);

    List<Map<String, Object>> selectAllPlacements();

    List<Map<String, Object>> selectPlacementsByMacs(@Param("macs") Collection<String> macs);

    List<Map<String, Object>> selectSiteStatusSensors(
            @Param("isAdmin") boolean isAdmin,
            @Param("macs") Collection<String> macs);

    List<Map<String, Object>> selectSiteEvents(
            @Param("isAdmin") boolean isAdmin,
            @Param("macs") Collection<String> macs,
            @Param("includeAcked") boolean includeAcked,
            @Param("limit") int limit);

    int ackSiteEvents(
            @Param("ackedBy") long ackedBy,
            @Param("note") String note,
            @Param("isAdmin") boolean isAdmin,
            @Param("macs") Collection<String> macs,
            @Param("all") boolean all,
            @Param("ids") Collection<Long> ids);

    int insertFloorPlan(Map<String, Object> param);

    int updateFloorPlanFile(
            @Param("id") long id,
            @Param("file") String file,
            @Param("width") Integer width,
            @Param("height") Integer height);

    String findFloorPlanFile(@Param("id") long id);

    int countFloorPlanById(@Param("id") long id);

    int updateFloorPlanName(@Param("id") long id, @Param("name") String name);

    int updateFloorPlanSortOrder(@Param("id") long id, @Param("sortOrder") int sortOrder);

    int deleteFloorPlan(@Param("id") long id);

    int deleteAllPlacements();

    int insertPlacement(
            @Param("mac") String mac,
            @Param("planId") long planId,
            @Param("x") double x,
            @Param("y") double y);
}
