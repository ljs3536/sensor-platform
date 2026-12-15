package com.sensorplatform.mapper;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

@Mapper
public interface StatsMapper {

    List<Map<String, Object>> selectVisibleStatsDevices(
            @Param("mac") String mac,
            @Param("ultrasonicOnly") boolean ultrasonicOnly,
            @Param("isAdmin") boolean isAdmin,
            @Param("allowedMacs") Collection<String> allowedMacs);

    int countStatProfileById(@Param("id") long id);

    Long findLatestStatProfileId();

    Map<String, Object> findStatProfileById(@Param("id") long id);

    List<Map<String, Object>> selectStatProfiles();

    int insertStatProfile(Map<String, Object> param);

    List<Map<String, Object>> selectMeasurementKinds(
            @Param("profileId") long profileId,
            @Param("macs") Collection<String> macs);

    Map<String, Object> findSrssLimitByMac(@Param("mac") String mac);

    Map<String, Object> selectVibrationSummary(
            @Param("mac") String mac,
            @Param("sensorType") String sensorType,
            @Param("profileId") long profileId,
            @Param("start") LocalDateTime start);

    Map<String, Object> findLatestVibrationMeasurement(
            @Param("mac") String mac,
            @Param("sensorType") String sensorType,
            @Param("profileId") long profileId);

    List<Map<String, Object>> selectVibrationSeriesHourly(
            @Param("mac") String mac,
            @Param("sensorType") String sensorType,
            @Param("profileId") long profileId,
            @Param("start") LocalDateTime start);

    List<Map<String, Object>> selectVibrationSeriesDaily(
            @Param("mac") String mac,
            @Param("sensorType") String sensorType,
            @Param("profileId") long profileId,
            @Param("start") LocalDateTime start);

    List<Map<String, Object>> selectUltraStatsBetween(
            @Param("mac") String mac,
            @Param("start") LocalDateTime start,
            @Param("end") LocalDateTime end);

    List<Map<String, Object>> selectUltraStatsSince(
            @Param("mac") String mac,
            @Param("start") LocalDateTime start);

    LocalDateTime findFirstUltraStatHour(@Param("mac") String mac);

    Map<String, Object> findLatestUltraStat(@Param("mac") String mac);

    String findStatMetaUpdatedAt();

    String findUltraStatMetaUpdatedAt();
}
