package com.sensorplatform.jobs.stats;

import java.util.List;
import java.util.Map;

/**
 * 매시간 진동·초음파 통계 집계 작업({@link StatsJob})이 사용하는 저장소 추상 인터페이스.
 * 운영은 {@link JdbcStatsStore}, 단위 테스트는 메모리 구현을 주입한다.
 */
public interface StatsStore {

    record ProfileRow(long id, Map<String, Object> settings) {}

    /** 부분 재집계 대기열 1건({@code stat_recompute}). {@code hour}는 {@code YYYY-MM-DD HH:00:00.000}. */
    record RecomputeItem(String mac, String sensorType, String hour, String requestedAt) {}

    /**
     * 패킷 별칭 {@code p}가 통계 제외 규칙({@code stat_exclusion})에 걸리지 않는다는 SQL 조건.
     * 통계 버킷 계산과 AI 학습 데이터 목록(제외 숨기기)이 같은 식을 쓴다.
     */
    String NOT_EXCLUDED_SQL = "NOT EXISTS (SELECT 1 FROM stat_exclusion se WHERE se.mac = p.mac AND ("
        + "(se.scope = 'range' AND (se.start_at IS NULL OR p.received_at >= se.start_at) "
        + "AND (se.end_at IS NULL OR p.received_at < se.end_at)) "
        + "OR (se.scope = 'packet' AND se.packet_id = p.id) "
        + "OR (se.scope = 'set' AND se.set_key = p.set_key)))";

    Map<String, Object> getSetting(String key);

    ProfileRow getActiveStatProfile();

    long createStatProfile(Map<String, Object> settings, String note, boolean activate);

    /** 메모가 정확히 {@code note}인 통계 기준이 하나라도 있는지(엔진 전환 1회 실행 판정). */
    boolean hasStatProfileWithNote(String note);

    String getStatMeta(String table, String key);

    void setStatMeta(String table, String key, String value);

    long getCursor(String cursorKey);

    void setCursor(String cursorKey, long throughId);

    void resetUltrasonicStats(String cursorKey);

    void resetVibrationStats(long profileId, String cursorKey);

    List<Map<String, Object>> fetchStablePacketsAfter(long cursorId, int stableWindowS, int limit, List<String> sensorTypes);

    List<Map<String, Object>> fetchUltraBucketRows(String mac, String startMs, String endMs);

    List<Map<String, Object>> fetchVibeBucketRows(String mac, String sensorType, String startMs, String endMs);

    void upsertUltraStat(Map<String, Object> agg, String computedAt);

    void upsertMeasurement(Map<String, Object> agg, String computedAt);

    void syncDeviceLastMeasurement(String mac, long profileId);

    /** 버킷의 패킷이 모두 제외(또는 계산 불가)되면 그 시간 통계 행을 지운다. */
    void deleteUltraStat(String mac, String hour);

    void deleteMeasurement(long profileId, String mac, String sensorType, String hour);

    /** 오래된 요청부터 최대 {@code limit}건. */
    List<RecomputeItem> fetchRecompute(int limit);

    /** 처리한 요청을 지운다. 처리 중 같은 버킷이 다시 요청됐으면({@code requested_at}이 더 늦으면) 남긴다. */
    void ackRecompute(RecomputeItem item);

    long countRecompute();

    boolean isNamedLockInUse(String lockName);

    String findRebuildTargetFromHeartbeat();
}
