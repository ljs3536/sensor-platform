package com.sensorplatform.mapper;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

@Mapper
public interface PacketMapper {

    List<Map<String, Object>> selectPacketRefsByIds(@Param("ids") Collection<Long> ids);

    List<Map<String, Object>> selectAdxlSets(
            @Param("mac") String mac,
            @Param("sensorType") String sensorType,
            @Param("startAt") String startAt,
            @Param("endAt") String endAt,
            @Param("source") String source,
            @Param("innerLimit") int innerLimit,
            @Param("limit") int limit);

    List<Map<String, Object>> selectPacketsForAnalysis(
            @Param("mac") String mac,
            @Param("sensorType") String sensorType,
            @Param("startAt") String startAt,
            @Param("endAt") String endAt,
            @Param("source") String source,
            @Param("limit") int limit);
}
