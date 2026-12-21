package com.sensorplatform.stats.mapper;

import com.sensorplatform.stats.vo.SrssLimitVO;
import com.sensorplatform.stats.vo.StatDeviceVO;
import com.sensorplatform.stats.vo.StatProfileVO;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/**
 * 진동 통계({@code measurement}, {@code stat_profile}, {@code srss_limit}, {@code stat_meta}) 및
 * 초음파 시간 통계({@code ultra_stat}, {@code ultra_stat_meta}) 조회 MyBatis 매퍼.
 * <p>
 * {@code measurement}·{@code ultra_stat} 집계 행은 통계 계산과 시계열 JSON에 열 이름 그대로 쓰이므로 Map으로 둔다.
 * SQL 정의는 {@code mapper/stats/StatsMapper.xml}에 위치한다.
 */
@Mapper
public interface StatsMapper {

    /** 통계 대시보드에 표시할 장치(이름 있음·표시 ON·권한 스코프) 목록을 조회한다. */
    List<StatDeviceVO> selectVisibleStatsDevices(
            @Param("mac") String mac,
            @Param("ultrasonicOnly") boolean ultrasonicOnly,
            @Param("isAdmin") boolean isAdmin,
            @Param("allowedMacs") Collection<String> allowedMacs);

    /** 지정된 진동 통계 기준 ID 존재 여부를 확인한다. */
    int countStatProfileById(@Param("id") long id);

    /** 가장 최근 생성된 {@code stat_profile.id}를 조회한다. */
    Long findLatestStatProfileId();

    /** 단일 {@code stat_profile} 행(설정 JSON·메모·생성 시각)을 조회한다. */
    StatProfileVO findStatProfileById(@Param("id") long id);

    /** 전체 {@code stat_profile} 목록과 프로파일별 집계 행 수를 최신순으로 조회한다. */
    List<StatProfileVO> selectStatProfiles();

    /** 새 진동 통계 기준({@code stat_profile}) 행을 등록한다. */
    int insertStatProfile(StatProfileVO profile);

    /** 활성 프로파일 기준으로 각 MAC에 집계된 진동 센서 종류(ADXL/PIEZO) 목록을 조회한다. */
    List<Map<String, Object>> selectMeasurementKinds(
            @Param("profileId") long profileId,
            @Param("macs") Collection<String> macs);

    /** 장치별 저장된 진동 SRSS 임계값({@code limit/good/caution})을 조회한다. */
    SrssLimitVO findSrssLimitByMac(@Param("mac") String mac);

    /** 특정 MAC·센서종류·프로파일의 기간 내 진동 SRSS 요약(평균·최대·초과 건수 등)을 조회한다. */
    Map<String, Object> selectVibrationSummary(
            @Param("mac") String mac,
            @Param("sensorType") String sensorType,
            @Param("profileId") long profileId,
            @Param("start") LocalDateTime start);

    /** 특정 MAC·센서종류·프로파일의 가장 최근 1건 진동 측정치를 조회한다. */
    Map<String, Object> findLatestVibrationMeasurement(
            @Param("mac") String mac,
            @Param("sensorType") String sensorType,
            @Param("profileId") long profileId);

    /** 진동 SRSS 시간별({@code hour}) 버킷 시계열을 조회한다. */
    List<Map<String, Object>> selectVibrationSeriesHourly(
            @Param("mac") String mac,
            @Param("sensorType") String sensorType,
            @Param("profileId") long profileId,
            @Param("start") LocalDateTime start);

    /** 진동 SRSS 일별({@code day}) 버킷 시계열을 조회한다. */
    List<Map<String, Object>> selectVibrationSeriesDaily(
            @Param("mac") String mac,
            @Param("sensorType") String sensorType,
            @Param("profileId") long profileId,
            @Param("start") LocalDateTime start);

    /** 초음파 기준 기간([start, end)) 산출용 {@code ultra_stat} 시간 행들을 조회한다. */
    List<Map<String, Object>> selectUltraStatsBetween(
            @Param("mac") String mac,
            @Param("start") LocalDateTime start,
            @Param("end") LocalDateTime end);

    /** 지정 시작 시각 이후의 초음파 시간 통계({@code ultra_stat}) 행들을 시간 오름차순으로 조회한다. */
    List<Map<String, Object>> selectUltraStatsSince(
            @Param("mac") String mac,
            @Param("start") LocalDateTime start);

    /** 해당 MAC의 가장 첫 번째 {@code ultra_stat} 집계 시각을 조회한다(자동 기준 시작점). */
    LocalDateTime findFirstUltraStatHour(@Param("mac") String mac);

    /** 해당 MAC의 가장 최근 {@code ultra_stat} 시간 통계 1건을 조회한다. */
    Map<String, Object> findLatestUltraStat(@Param("mac") String mac);

    /** 진동 통계 메타 테이블({@code stat_meta})의 마지막 갱신 시각을 조회한다. */
    String findStatMetaUpdatedAt();

    /** 초음파 통계 메타 테이블({@code ultra_stat_meta})의 마지막 갱신 시각을 조회한다. */
    String findUltraStatMetaUpdatedAt();
}
