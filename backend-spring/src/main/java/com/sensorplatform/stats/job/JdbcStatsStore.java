package com.sensorplatform.stats.job;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sensorplatform.common.job.JobDatabase;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.stereotype.Component;

/**
 * {@link JobDatabase}(작업 전용 커넥션 풀) 기반 {@link StatsStore} 구현체.
 * MariaDB {@code packet}, {@code measurement}, {@code ultra_stat}, {@code stat_profile}, {@code worker_cursor}에 접근한다.
 */
@Component
public class JdbcStatsStore implements StatsStore {

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private final JobDatabase db;
    private final ObjectMapper mapper;

    public JdbcStatsStore(JobDatabase db, ObjectMapper mapper) {
        this.db = db;
        this.mapper = mapper;
    }

    @Override
    public Map<String, Object> getSetting(String key) {
        List<String> rows = db.jdbc().query(
            "SELECT value FROM app_setting WHERE `key` = :k",
            Map.of("k", key),
            (rs, i) -> rs.getString(1)
        );
        if (rows.isEmpty() || rows.get(0) == null) return null;
        return parseMap(rows.get(0));
    }

    @Override
    public ProfileRow getActiveStatProfile() {
        Map<String, Object> active = getSetting("stat_profile_active");
        if (active != null && active.get("id") instanceof Number n) {
            List<ProfileRow> rows = db.jdbc().query(
                "SELECT id, settings FROM stat_profile WHERE id = :id",
                Map.of("id", n.longValue()),
                (rs, i) -> new ProfileRow(rs.getLong("id"), parseMap(rs.getString("settings")))
            );
            if (!rows.isEmpty()) return rows.get(0);
        }
        List<ProfileRow> latest = db.jdbc().query(
            "SELECT id, settings FROM stat_profile ORDER BY id DESC LIMIT 1",
            Map.of(),
            (rs, i) -> new ProfileRow(rs.getLong("id"), parseMap(rs.getString("settings")))
        );
        return latest.isEmpty() ? null : latest.get(0);
    }

    @Override
    public long createStatProfile(Map<String, Object> settings, String note, boolean activate) {
        String json = toJson(settings);
        Long id = db.tx().execute(status -> {
            org.springframework.jdbc.support.KeyHolder kh = new org.springframework.jdbc.support.GeneratedKeyHolder();
            MapSqlParameterSource p = new MapSqlParameterSource()
                .addValue("settings", json)
                .addValue("note", note == null ? "" : note);
            db.jdbc().update("INSERT INTO stat_profile (settings, note) VALUES (:settings, :note)", p, kh);
            long newId = kh.getKey().longValue();
            if (activate) {
                String activeJson = toJson(Map.of("id", newId));
                db.jdbc().update(
                    "INSERT INTO app_setting (`key`, value) VALUES ('stat_profile_active', :v) "
                        + "ON DUPLICATE KEY UPDATE value = VALUES(value)",
                    Map.of("v", activeJson)
                );
            }
            return newId;
        });
        return id == null ? 0L : id;
    }

    @Override
    public boolean hasStatProfileWithNote(String note) {
        Integer n = db.jdbc().queryForObject(
            "SELECT COUNT(*) FROM stat_profile WHERE note = :note", Map.of("note", note), Integer.class);
        return n != null && n > 0;
    }

    @Override
    public String getStatMeta(String table, String key) {
        String tbl = validateMetaTable(table);
        List<String> rows = db.jdbc().query(
            "SELECT value FROM " + tbl + " WHERE `key` = :k",
            Map.of("k", key),
            (rs, i) -> rs.getString(1)
        );
        return rows.isEmpty() ? "" : (rows.get(0) == null ? "" : rows.get(0));
    }

    @Override
    public void setStatMeta(String table, String key, String value) {
        String tbl = validateMetaTable(table);
        db.jdbc().update(
            "INSERT INTO " + tbl + " (`key`, value) VALUES (:k, :v) ON DUPLICATE KEY UPDATE value = VALUES(value)",
            Map.of("k", key, "v", value == null ? "" : value)
        );
    }

    private static String validateMetaTable(String table) {
        if ("stat_meta".equals(table) || "ultra_stat_meta".equals(table)) return table;
        throw new IllegalArgumentException("Unsupported meta table: " + table);
    }

    @Override
    public long getCursor(String cursorKey) {
        List<Long> rows = db.jdbc().query(
            "SELECT through_id FROM worker_cursor WHERE cursor_key = :k",
            Map.of("k", cursorKey),
            (rs, i) -> rs.getLong(1)
        );
        return rows.isEmpty() ? 0L : rows.get(0);
    }

    @Override
    public void setCursor(String cursorKey, long throughId) {
        db.jdbc().update(
            "INSERT INTO worker_cursor (cursor_key, through_id) VALUES (:k, :id) "
                + "ON DUPLICATE KEY UPDATE through_id = GREATEST(through_id, VALUES(through_id))",
            Map.of("k", cursorKey, "id", throughId)
        );
    }

    @Override
    public void resetUltrasonicStats(String cursorKey) {
        db.tx().executeWithoutResult(status -> {
            db.jdbc().update("DELETE FROM ultra_stat", Map.of());
            db.jdbc().update("DELETE FROM worker_cursor WHERE cursor_key = :k", Map.of("k", cursorKey));
        });
    }

    @Override
    public void resetVibrationStats(long profileId, String cursorKey) {
        db.tx().executeWithoutResult(status -> {
            db.jdbc().update("DELETE FROM measurement WHERE profile_id = :pid", Map.of("pid", profileId));
            db.jdbc().update("DELETE FROM worker_cursor WHERE cursor_key = :k", Map.of("k", cursorKey));
        });
    }

    @Override
    public List<Map<String, Object>> fetchStablePacketsAfter(long cursorId, int stableWindowS, int limit, List<String> sensorTypes) {
        MapSqlParameterSource p = new MapSqlParameterSource()
            .addValue("cid", cursorId)
            .addValue("win", Math.max(0, stableWindowS))
            .addValue("lim", limit)
            .addValue("types", sensorTypes);
        return db.jdbc().queryForList(
            "SELECT id, mac, received_at, sensor_type FROM packet "
                + "WHERE id > :cid AND inserted_at < DATE_SUB(NOW(3), INTERVAL :win SECOND) "
                + "AND sensor_type IN (:types) ORDER BY id ASC LIMIT :lim",
            p
        );
    }

    @Override
    public List<Map<String, Object>> fetchUltraBucketRows(String mac, String startMs, String endMs) {
        return db.jdbc().queryForList(
            "SELECT p.id, p.mac, p.received_at, p.sensor_data_hex FROM packet p "
                + "WHERE p.mac = :mac AND p.sensor_type = 'ULTRASONIC' "
                + "AND p.received_at >= :s AND p.received_at < :e AND " + NOT_EXCLUDED_SQL + " ORDER BY p.id ASC",
            Map.of("mac", mac, "s", startMs, "e", endMs)
        );
    }

    @Override
    public List<Map<String, Object>> fetchVibeBucketRows(String mac, String sensorType, String startMs, String endMs) {
        return db.jdbc().queryForList(
            "SELECT p.id, p.mac, p.received_at, p.sensor_type, p.axis, p.seq, "
                + "p.sample_rate, p.sample_count, p.sensor_data_hex, p.source, p.acq_status "
                + "FROM packet p WHERE p.mac = :mac AND p.sensor_type = :st "
                + "AND p.received_at >= :s AND p.received_at < :e AND " + NOT_EXCLUDED_SQL + " ORDER BY p.id ASC",
            Map.of("mac", mac, "st", sensorType, "s", startMs, "e", endMs)
        );
    }

    @Override
    public void upsertUltraStat(Map<String, Object> agg, String computedAt) {
        MapSqlParameterSource p = new MapSqlParameterSource()
            .addValue("mac", agg.get("mac"))
            .addValue("hour", agg.get("hour"))
            .addValue("packet_count", agg.get("packet_count"))
            .addValue("overall_db", agg.get("overall_db"))
            .addValue("overall_db_max", agg.get("overall_db_max"))
            .addValue("peak_db", agg.get("peak_db"))
            .addValue("peak_db_max", agg.get("peak_db_max"))
            .addValue("peak_khz", agg.get("peak_khz"))
            .addValue("band_low_db", agg.get("band_low_db"))
            .addValue("band_mid_db", agg.get("band_mid_db"))
            .addValue("band_high_db", agg.get("band_high_db"))
            .addValue("floor_db", agg.get("floor_db"))
            .addValue("prominence_db", agg.get("prominence_db"))
            .addValue("peak_hist", agg.get("peak_hist"))
            .addValue("first_at", agg.get("first_at"))
            .addValue("last_at", agg.get("last_at"))
            .addValue("first_id", agg.get("first_id"))
            .addValue("through_id", agg.get("through_id"))
            .addValue("computed_at", computedAt);
        db.jdbc().update(
            "INSERT INTO ultra_stat ("
                + "mac, hour, packet_count, overall_db, overall_db_max, "
                + "peak_db, peak_db_max, peak_khz, band_low_db, band_mid_db, band_high_db, "
                + "floor_db, prominence_db, peak_hist, first_at, last_at, first_id, through_id, computed_at"
                + ") VALUES ("
                + ":mac, :hour, :packet_count, :overall_db, :overall_db_max, "
                + ":peak_db, :peak_db_max, :peak_khz, :band_low_db, :band_mid_db, :band_high_db, "
                + ":floor_db, :prominence_db, :peak_hist, :first_at, :last_at, :first_id, :through_id, :computed_at"
                + ") ON DUPLICATE KEY UPDATE "
                + "packet_count = VALUES(packet_count), overall_db = VALUES(overall_db), "
                + "overall_db_max = VALUES(overall_db_max), peak_db = VALUES(peak_db), "
                + "peak_db_max = VALUES(peak_db_max), peak_khz = VALUES(peak_khz), "
                + "band_low_db = VALUES(band_low_db), band_mid_db = VALUES(band_mid_db), "
                + "band_high_db = VALUES(band_high_db), floor_db = VALUES(floor_db), "
                + "prominence_db = VALUES(prominence_db), peak_hist = VALUES(peak_hist), "
                + "first_at = VALUES(first_at), last_at = VALUES(last_at), "
                + "first_id = VALUES(first_id), through_id = VALUES(through_id), computed_at = VALUES(computed_at)",
            p
        );
    }

    @Override
    public void upsertMeasurement(Map<String, Object> agg, String computedAt) {
        MapSqlParameterSource p = new MapSqlParameterSource()
            .addValue("profile_id", agg.get("profile_id"))
            .addValue("mac", agg.get("mac"))
            .addValue("sensor_type", agg.get("sensor_type"))
            .addValue("hour", agg.get("hour"))
            .addValue("srss_mms", agg.get("srss_mms"))
            .addValue("srss_mms_max", agg.get("srss_mms_max"))
            .addValue("x_mms", agg.get("x_mms"))
            .addValue("y_mms", agg.get("y_mms"))
            .addValue("z_mms", agg.get("z_mms"))
            .addValue("srss", agg.get("srss"))
            .addValue("rms", agg.get("rms"))
            .addValue("peak", agg.get("peak"))
            .addValue("set_count", agg.get("set_count"))
            .addValue("first_at", agg.get("first_at"))
            .addValue("last_at", agg.get("last_at"))
            .addValue("received_at", agg.get("received_at"))
            .addValue("first_id", agg.get("first_id"))
            .addValue("through_id", agg.get("through_id"))
            .addValue("g_per_lsb", agg.get("g_per_lsb"))
            .addValue("sample_rate", agg.get("sample_rate"))
            .addValue("sample_count", agg.get("sample_count"))
            .addValue("computed_at", computedAt);
        db.jdbc().update(
            "INSERT INTO measurement ("
                + "profile_id, mac, sensor_type, hour, srss_mms, srss_mms_max, x_mms, y_mms, z_mms, "
                + "srss, rms, peak, set_count, first_at, last_at, received_at, first_id, through_id, "
                + "g_per_lsb, sample_rate, sample_count, computed_at"
                + ") VALUES ("
                + ":profile_id, :mac, :sensor_type, :hour, :srss_mms, :srss_mms_max, :x_mms, :y_mms, :z_mms, "
                + ":srss, :rms, :peak, :set_count, :first_at, :last_at, :received_at, :first_id, :through_id, "
                + ":g_per_lsb, :sample_rate, :sample_count, :computed_at"
                + ") ON DUPLICATE KEY UPDATE "
                + "srss_mms = VALUES(srss_mms), srss_mms_max = VALUES(srss_mms_max), "
                + "x_mms = VALUES(x_mms), y_mms = VALUES(y_mms), z_mms = VALUES(z_mms), "
                + "srss = VALUES(srss), rms = VALUES(rms), peak = VALUES(peak), set_count = VALUES(set_count), "
                + "first_at = VALUES(first_at), last_at = VALUES(last_at), received_at = VALUES(received_at), "
                + "first_id = VALUES(first_id), through_id = VALUES(through_id), "
                + "g_per_lsb = VALUES(g_per_lsb), sample_rate = VALUES(sample_rate), "
                + "sample_count = VALUES(sample_count), computed_at = VALUES(computed_at)",
            p
        );
    }

    @Override
    public void syncDeviceLastMeasurement(String mac, long profileId) {
        List<Long> ids = db.jdbc().query(
            "SELECT id FROM measurement WHERE mac = :mac AND profile_id = :pid ORDER BY last_at DESC, id DESC LIMIT 1",
            Map.of("mac", mac, "pid", profileId),
            (rs, i) -> rs.getLong(1)
        );
        // 제외로 그 장치의 통계가 모두 사라졌으면 NULL로 비운다(지워진 행을 가리키지 않게).
        MapSqlParameterSource p = new MapSqlParameterSource().addValue("mid", ids.isEmpty() ? null : ids.get(0)).addValue("mac", mac);
        db.jdbc().update("UPDATE device SET last_measurement_id = :mid WHERE mac = :mac", p);
    }

    @Override
    public void deleteUltraStat(String mac, String hour) {
        db.jdbc().update("DELETE FROM ultra_stat WHERE mac = :mac AND hour = :h", Map.of("mac", mac, "h", hour));
    }

    @Override
    public void deleteMeasurement(long profileId, String mac, String sensorType, String hour) {
        db.jdbc().update("DELETE FROM measurement WHERE profile_id = :pid AND mac = :mac AND sensor_type = :st AND hour = :h",
            Map.of("pid", profileId, "mac", mac, "st", sensorType, "h", hour));
    }

    @Override
    public List<RecomputeItem> fetchRecompute(int limit) {
        return db.jdbc().query(
            "SELECT mac, sensor_type, DATE_FORMAT(hour, '%Y-%m-%d %H:00:00.000') AS h, "
                + "DATE_FORMAT(requested_at, '%Y-%m-%d %H:%i:%s.%f') AS r "
                + "FROM stat_recompute ORDER BY requested_at ASC, mac, sensor_type, hour LIMIT :lim",
            Map.of("lim", limit),
            (rs, i) -> new RecomputeItem(rs.getString("mac"), rs.getString("sensor_type"), rs.getString("h"), rs.getString("r")));
    }

    @Override
    public void ackRecompute(RecomputeItem item) {
        db.jdbc().update(
            "DELETE FROM stat_recompute WHERE mac = :mac AND sensor_type = :st AND hour = :h AND requested_at <= :r",
            Map.of("mac", item.mac(), "st", item.sensorType(), "h", item.hour(), "r", item.requestedAt()));
    }

    @Override
    public long countRecompute() {
        Long n = db.jdbc().queryForObject("SELECT COUNT(*) FROM stat_recompute", Map.of(), Long.class);
        return n == null ? 0L : n;
    }

    @Override
    public boolean isNamedLockInUse(String lockName) {
        return db.isNamedLockInUse(lockName);
    }

    @Override
    public String findRebuildTargetFromHeartbeat() {
        List<String> rows = db.jdbc().query(
            "SELECT detail FROM worker_heartbeat WHERE name = 'stats_rebuild'",
            Map.of(),
            (rs, i) -> rs.getString(1)
        );
        if (rows.isEmpty() || rows.get(0) == null) return "";
        Map<String, Object> m = parseMap(rows.get(0));
        Object t = m.get("target");
        return t == null ? "" : String.valueOf(t);
    }

    private Map<String, Object> parseMap(String json) {
        if (json == null || json.isBlank()) return new LinkedHashMap<>();
        try {
            Map<String, Object> m = mapper.readValue(json, MAP_TYPE);
            return m == null ? new LinkedHashMap<>() : m;
        } catch (Exception ex) {
            return new LinkedHashMap<>();
        }
    }

    private String toJson(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (Exception ex) {
            throw new IllegalStateException("JSON 직렬화 실패", ex);
        }
    }
}
