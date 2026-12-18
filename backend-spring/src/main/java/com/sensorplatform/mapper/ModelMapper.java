package com.sensorplatform.mapper;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/**
 * 초음파 AI 진단모델({@code ai_model}), 학습 패킷 매핑({@code ai_model_packet}), 추론 결과({@code ai_infer}) MyBatis 매퍼.
 * <p>
 * SQL 정의는 {@code mapper/ModelMapper.xml}에 위치한다.
 */
@Mapper
public interface ModelMapper {

    /** 모델 ID로 {@code ai_model} 단건 상세를 조회한다. */
    Map<String, Object> findModelById(@Param("id") long id);

    /** 시스템 기본 공용 모델({@code is_default = 1})을 조회한다. */
    Map<String, Object> findDefaultModel();

    /** 현재 진행 중({@code training})인 가장 최근 학습 모델 정보를 조회한다. */
    Map<String, Object> findLatestTrainingModel();

    /** 동시 학습 직렬화를 위해 기본 모델 행에 비관적 행 잠금({@code FOR UPDATE})을 건다. */
    Long lockDefaultModelForUpdate(@Param("fileKey") String fileKey);

    /** 현재 {@code training} 상태인 모델이 있는지 조회한다. */
    Map<String, Object> findBusyTrainingModel();

    /** 동일한 모델 이름의 중복 건수를 조회한다. */
    int countModelByName(@Param("name") String name);

    /** 신규 {@code ai_model} 행을 {@code training} 상태로 삽입한다(생성 키는 {@code param.id}에 주입). */
    int insertModel(Map<String, Object> param);

    /** 학습에 사용된 패킷 ID 목록을 {@code ai_model_packet}에 일괄 삽입한다. */
    int insertModelPackets(@Param("modelId") long modelId, @Param("packetIds") List<Long> packetIds);

    /** 진동 학습 패킷을 세트 키와 함께 기록한다({@code items}: {@code packetId}, {@code setKey}). */
    int insertModelPacketsWithSet(@Param("modelId") long modelId, @Param("items") List<Map<String, Object>> items);

    /** 학습 큐 등록 실패 시 {@code training} 상태를 즉시 {@code failed}로 전환한다. */
    int markTrainingFailed(@Param("id") long id, @Param("error") String error);

    /** 학습 실패 시 소요 시간({@code train_seconds})과 오류 메시지를 기록한다. */
    int markTrainingFailedWithSeconds(@Param("id") long id, @Param("error") String error, @Param("trainSeconds") Double trainSeconds);

    /** 학습 완료 시 {@code ready} 상태와 점수 통계·임계치·소요 시간을 기록한다. */
    int markTrainingReady(Map<String, Object> param);

    /** 진행 중인 학습 모델의 상태를 {@code canceled}로 전환한다. */
    int markTrainingCanceled(@Param("id") long id);

    /** 수동/자동 추론 결과 1건을 {@code ai_infer}에 삽입한다(생성 키는 {@code param.id}에 주입). */
    int insertAiInfer(Map<String, Object> param);

    /** DB에 존재하는 모든 모델의 {@code file_key} 목록을 조회한다(고아 파일 정리용). */
    List<String> listAllModelFileKeys();

    /** 현재 {@code status = 'training'}인 모델 목록을 조회한다(완료 동기화·고아 정리용). */
    List<Map<String, Object>> selectTrainingModels();

    /** 모델 ID의 현재 상태 문자열({@code status})을 조회한다. */
    String findModelStatusById(@Param("id") long id);

    /** {@code training} 상태가 아닌 모델만 조건부 삭제한다(경쟁 상태 방지). */
    int deleteNonTrainingModel(@Param("id") long id);

    /** 모델 이름을 변경한다. */
    int updateModelName(@Param("id") long id, @Param("name") String name);

    /** 모델 이상 판정 임계값({@code threshold})을 갱신한다. */
    int updateModelThreshold(@Param("id") long id, @Param("threshold") double threshold);

    /** 사용자 권한 스코프 및 선택 MAC 기준으로 모델 목록과 적용 장치 수를 조회한다. */
    List<Map<String, Object>> selectModels(
            @Param("domain") String domain,
            @Param("mac") String mac,
            @Param("isAdmin") boolean isAdmin,
            @Param("allowedMacs") Collection<String> allowedMacs);

    /** 모델의 학습 정상 점수 분포 JSON({@code train_scores})을 조회한다. */
    String findModelTrainScores(@Param("id") long id);

    /** 모델 학습에 사용된 패킷 개수를 조회한다. */
    long countModelPackets(@Param("id") long id);

    /** 해당 모델이 적용 중인 장치 목록(기본 모델은 {@code active_model_id IS NULL} 포함)을 조회한다. */
    List<Map<String, Object>> selectAppliedDevices(
            @Param("modelId") long modelId,
            @Param("vibration") boolean vibration,
            @Param("isDefault") boolean isDefault,
            @Param("isAdmin") boolean isAdmin,
            @Param("allowedMacs") Collection<String> allowedMacs);

    /** 모델의 추론 누적 건수·이상 판정 건수·최근 추론 시각 요약을 조회한다. */
    Map<String, Object> selectModelInferStats(
            @Param("modelId") long modelId,
            @Param("isAdmin") boolean isAdmin,
            @Param("allowedMacs") Collection<String> allowedMacs);

    /** 모델 학습에 투입된 패킷 목록 메타데이터를 조회한다. */
    List<Map<String, Object>> selectModelPackets(@Param("modelId") long modelId);

    /** 조건에 맞는 초음파 패킷 총 건수를 조회한다(데이터 확인/학습 선택용). */
    long countUltraPackets(
            @Param("mac") String mac,
            @Param("startAt") String startAt,
            @Param("endAt") String endAt,
            @Param("analyzed") String analyzed,
            @Param("anomaly") Boolean anomaly,
            @Param("scoreMin") Double scoreMin,
            @Param("scoreMax") Double scoreMax,
            @Param("trainOf") Long trainOf,
            @Param("hideExcluded") boolean hideExcluded);

    /** 필터 조건에 해당하는 초음파 패킷 ID 목록을 상한 내에서 일괄 조회한다(일괄 학습/추론 선택용). */
    List<Map<String, Object>> selectUltraPacketIds(
            @Param("mac") String mac,
            @Param("startAt") String startAt,
            @Param("endAt") String endAt,
            @Param("analyzed") String analyzed,
            @Param("anomaly") Boolean anomaly,
            @Param("scoreMin") Double scoreMin,
            @Param("scoreMax") Double scoreMax,
            @Param("trainOf") Long trainOf,
            @Param("hideExcluded") boolean hideExcluded,
            @Param("limit") int limit);

    /** 초음파 패킷 페이지 목록을 자동/수동 추론 결과와 조인하여 조회한다. */
    List<Map<String, Object>> selectUltraPackets(
            @Param("mac") String mac,
            @Param("startAt") String startAt,
            @Param("endAt") String endAt,
            @Param("analyzed") String analyzed,
            @Param("anomaly") Boolean anomaly,
            @Param("scoreMin") Double scoreMin,
            @Param("scoreMax") Double scoreMax,
            @Param("trainOf") Long trainOf,
            @Param("hideExcluded") boolean hideExcluded,
            @Param("manualModel") long manualModel,
            @Param("limit") int limit,
            @Param("offset") long offset);

    /** 단일 패킷에 대해 수행된 모든 모델의 추론 이력을 조회한다. */
    List<Map<String, Object>> selectPacketInferHistory(@Param("packetId") long packetId);

    /** 추론 이력 페이지네이션을 위한 전체 건수를 조회한다. */
    long countInferHistory(
            @Param("mac") String mac,
            @Param("isAdmin") boolean isAdmin,
            @Param("allowedMacs") Collection<String> allowedMacs,
            @Param("modelId") long modelId,
            @Param("domain") String domain,
            @Param("source") String source,
            @Param("startAt") String startAt,
            @Param("endAt") String endAt,
            @Param("anomaly") Boolean anomaly);

    /** 조건 및 권한 스코프에 따른 추론 이력 목록을 페이징 조회한다. */
    List<Map<String, Object>> selectInferHistory(
            @Param("mac") String mac,
            @Param("isAdmin") boolean isAdmin,
            @Param("allowedMacs") Collection<String> allowedMacs,
            @Param("modelId") long modelId,
            @Param("domain") String domain,
            @Param("source") String source,
            @Param("startAt") String startAt,
            @Param("endAt") String endAt,
            @Param("anomaly") Boolean anomaly,
            @Param("limit") int limit,
            @Param("offset") long offset);

    /** 수동({@code source='manual'}) 추론 이력을 조건·권한 범위 내에서 삭제한다(자동 이력은 보호). */
    int deleteManualInferHistory(
            @Param("ids") Collection<Long> ids,
            @Param("mac") String mac,
            @Param("modelId") Long modelId,
            @Param("isAdmin") boolean isAdmin,
            @Param("allowedMacs") Collection<String> allowedMacs);

    // ---------------- Phase E 진동 AI ----------------

    /** 진동 표본(PIEZO 패킷 / ADXL 완성 세트) 건수. */
    long countVibSamples(
            @Param("mac") String mac,
            @Param("sensorType") String sensorType,
            @Param("startAt") String startAt,
            @Param("endAt") String endAt,
            @Param("analyzed") String analyzed,
            @Param("anomaly") Boolean anomaly,
            @Param("trainOf") Long trainOf,
            @Param("hideExcluded") boolean hideExcluded);

    /** 진동 표본 페이지(최신 자동 추론 결과 포함). */
    List<Map<String, Object>> selectVibSamples(
            @Param("mac") String mac,
            @Param("sensorType") String sensorType,
            @Param("startAt") String startAt,
            @Param("endAt") String endAt,
            @Param("analyzed") String analyzed,
            @Param("anomaly") Boolean anomaly,
            @Param("trainOf") Long trainOf,
            @Param("hideExcluded") boolean hideExcluded,
            @Param("limit") int limit,
            @Param("offset") long offset);

    /** 진동 표본 1건(ADXL은 setKey, PIEZO는 packetId)의 최근 추론 이력. */
    List<Map<String, Object>> selectVibSampleInferHistory(@Param("mac") String mac, @Param("packetId") Long packetId, @Param("setKey") String setKey);

    /** 모델 학습 패킷과 세트 키. */
    List<Map<String, Object>> selectModelSampleKeys(@Param("modelId") long modelId);
}
