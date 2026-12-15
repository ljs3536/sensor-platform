package com.sensorplatform.mapper;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

@Mapper
public interface ModelMapper {

    Map<String, Object> findModelById(@Param("id") long id);

    Map<String, Object> findDefaultModel();

    Map<String, Object> findLatestTrainingModel();

    Long lockDefaultModelForUpdate(@Param("fileKey") String fileKey);

    Map<String, Object> findBusyTrainingModel();

    int countModelByName(@Param("name") String name);

    int insertModel(Map<String, Object> param);

    int insertModelPackets(@Param("modelId") long modelId, @Param("packetIds") List<Long> packetIds);

    int markTrainingFailed(@Param("id") long id, @Param("error") String error);

    int markTrainingCanceled(@Param("id") long id);

    String findModelStatusById(@Param("id") long id);

    int deleteNonTrainingModel(@Param("id") long id);

    int updateModelName(@Param("id") long id, @Param("name") String name);

    int updateModelThreshold(@Param("id") long id, @Param("threshold") double threshold);

    List<Map<String, Object>> selectModels(
            @Param("mac") String mac,
            @Param("isAdmin") boolean isAdmin,
            @Param("allowedMacs") Collection<String> allowedMacs);

    String findModelTrainScores(@Param("id") long id);

    long countModelPackets(@Param("id") long id);

    List<Map<String, Object>> selectAppliedDevices(
            @Param("modelId") long modelId,
            @Param("isDefault") boolean isDefault,
            @Param("isAdmin") boolean isAdmin,
            @Param("allowedMacs") Collection<String> allowedMacs);

    Map<String, Object> selectModelInferStats(
            @Param("modelId") long modelId,
            @Param("isAdmin") boolean isAdmin,
            @Param("allowedMacs") Collection<String> allowedMacs);

    List<Map<String, Object>> selectModelPackets(@Param("modelId") long modelId);

    long countUltraPackets(
            @Param("mac") String mac,
            @Param("startAt") String startAt,
            @Param("endAt") String endAt,
            @Param("analyzed") String analyzed,
            @Param("anomaly") Boolean anomaly,
            @Param("scoreMin") Double scoreMin,
            @Param("scoreMax") Double scoreMax);

    List<Map<String, Object>> selectUltraPacketIds(
            @Param("mac") String mac,
            @Param("startAt") String startAt,
            @Param("endAt") String endAt,
            @Param("analyzed") String analyzed,
            @Param("anomaly") Boolean anomaly,
            @Param("scoreMin") Double scoreMin,
            @Param("scoreMax") Double scoreMax,
            @Param("limit") int limit);

    List<Map<String, Object>> selectUltraPackets(
            @Param("mac") String mac,
            @Param("startAt") String startAt,
            @Param("endAt") String endAt,
            @Param("analyzed") String analyzed,
            @Param("anomaly") Boolean anomaly,
            @Param("scoreMin") Double scoreMin,
            @Param("scoreMax") Double scoreMax,
            @Param("manualModel") long manualModel,
            @Param("limit") int limit,
            @Param("offset") long offset);

    List<Map<String, Object>> selectPacketInferHistory(@Param("packetId") long packetId);

    long countInferHistory(
            @Param("mac") String mac,
            @Param("isAdmin") boolean isAdmin,
            @Param("allowedMacs") Collection<String> allowedMacs,
            @Param("modelId") long modelId,
            @Param("source") String source,
            @Param("startAt") String startAt,
            @Param("endAt") String endAt,
            @Param("anomaly") Boolean anomaly);

    List<Map<String, Object>> selectInferHistory(
            @Param("mac") String mac,
            @Param("isAdmin") boolean isAdmin,
            @Param("allowedMacs") Collection<String> allowedMacs,
            @Param("modelId") long modelId,
            @Param("source") String source,
            @Param("startAt") String startAt,
            @Param("endAt") String endAt,
            @Param("anomaly") Boolean anomaly,
            @Param("limit") int limit,
            @Param("offset") long offset);

    int deleteManualInferHistory(
            @Param("ids") Collection<Long> ids,
            @Param("mac") String mac,
            @Param("modelId") Long modelId,
            @Param("isAdmin") boolean isAdmin,
            @Param("allowedMacs") Collection<String> allowedMacs);
}
