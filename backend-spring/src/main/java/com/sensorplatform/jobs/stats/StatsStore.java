package com.sensorplatform.jobs.stats;

import java.util.List;
import java.util.Map;

/**
 * 매시간 진동·초음파 통계 집계 작업({@link StatsJob})이 사용하는 저장소 추상 인터페이스.
 * 운영은 {@link JdbcStatsStore}, 단위 테스트는 메모리 구현을 주입한다.
 */
public interface StatsStore {

    record ProfileRow(long id, Map<String, Object> settings) {}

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

    boolean isNamedLockInUse(String lockName);

    String findRebuildTargetFromHeartbeat();
}
