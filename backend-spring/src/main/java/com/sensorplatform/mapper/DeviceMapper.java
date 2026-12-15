package com.sensorplatform.mapper;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

@Mapper
public interface DeviceMapper {

    List<Map<String, Object>> selectDevices(
            @Param("named") boolean named,
            @Param("sensorType") String sensorType,
            @Param("unassigned") boolean unassigned,
            @Param("isAdmin") boolean isAdmin,
            @Param("macs") Collection<String> macs);

    Map<String, Object> findDeviceDetail(@Param("mac") String mac);

    long countPacketsByMac(@Param("mac") String mac);

    int ensureDevice(@Param("mac") String mac);

    int updateDisplayName(@Param("mac") String mac, @Param("displayName") String displayName);

    int updateLocation(@Param("mac") String mac, @Param("location") String location);

    int updateMeta(@Param("mac") String mac, @Param("meta") String meta);

    String findPhotoFile(@Param("mac") String mac);

    int updatePhotoFile(@Param("mac") String mac, @Param("photoFile") String photoFile);

    int deletePlacementByMac(@Param("mac") String mac);

    int deleteSiteStateByMac(@Param("mac") String mac);

    int deleteSrssLimitByMac(@Param("mac") String mac);

    int deleteGroupDeviceByMac(@Param("mac") String mac);

    int deleteDevice(@Param("mac") String mac);

    int updateVisible(@Param("mac") String mac, @Param("visible") boolean visible);

    int updateKindView(@Param("mac") String mac, @Param("kindView") String kindView);

    int upsertSrssLimit(
            @Param("mac") String mac,
            @Param("limitMmS") Double limitMmS,
            @Param("goodMmS") Double goodMmS,
            @Param("cautionMmS") Double cautionMmS);

    Map<String, Object> findModelBasicById(@Param("id") long id);

    int updateActiveModel(
            @Param("mac") String mac,
            @Param("autoInferEnabled") boolean autoInferEnabled,
            @Param("activeModelId") Long activeModelId);

    String findLastSensorByMac(@Param("mac") String mac);

    Long findActiveModelIdByMac(@Param("mac") String mac);
}
