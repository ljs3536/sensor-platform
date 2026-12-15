package com.sensorplatform.mapper;

import java.util.List;
import java.util.Map;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

@Mapper
public interface SystemMapper {

    Integer ping();

    String findSettingValue(@Param("key") String key);

    int upsertSetting(@Param("key") String key, @Param("value") String value);

    int insertAuditLog(
            @Param("userId") Long userId,
            @Param("username") String username,
            @Param("action") String action,
            @Param("targetMac") String targetMac,
            @Param("detail") String detail,
            @Param("ipAddr") String ipAddr);

    long countAuditLogs(
            @Param("userId") Long userId,
            @Param("mac") String mac,
            @Param("action") String action,
            @Param("start") String start,
            @Param("end") String end);

    List<Map<String, Object>> selectAuditLogs(
            @Param("userId") Long userId,
            @Param("mac") String mac,
            @Param("action") String action,
            @Param("start") String start,
            @Param("end") String end,
            @Param("limit") int limit,
            @Param("offset") int offset);

    int deleteSessionsByUsername(@Param("username") String username);

    int deleteOtherSessionsByUsername(
            @Param("username") String username,
            @Param("keepSessionId") String keepSessionId);
}
