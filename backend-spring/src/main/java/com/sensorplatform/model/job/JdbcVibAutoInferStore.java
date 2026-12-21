package com.sensorplatform.model.job;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sensorplatform.common.job.JobDatabase;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Component;

/**
 * {@link JobDatabase} 기반 {@link VibAutoInferStore} 구현체 (Phase E).
 */
@Component
public class JdbcVibAutoInferStore implements VibAutoInferStore {

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};
    private static final String DSP_COLUMNS =
        "id, mac, received_at, inserted_at, gw_mac, sensor_type, axis, seq, tick, battery, sample_rate, sample_count, "
            + "payload_bytes, sensor_data_hex, min_khz, interval_hz, freq_start_khz, freq_end_khz, set_key, set_no, source, "
            + "acq_status, ap_ssid, ap_rssi, mcu_temp, rev";

    private final JobDatabase db;
    private final ObjectMapper mapper;

    public JdbcVibAutoInferStore(JobDatabase db, ObjectMapper mapper) {
        this.db = db;
        this.mapper = mapper;
    }

    @Override
    public Map<String, Object> vibSettings() {
        List<String> rows = db.jdbc().query("SELECT value FROM app_setting WHERE `key` = 'auto_infer_vib'", Map.of(),
            (rs, i) -> rs.getString(1));
        if (rows.isEmpty() || rows.get(0) == null) return Map.of();
        try {
            Map<String, Object> m = mapper.readValue(rows.get(0), MAP_TYPE);
            return m == null ? Map.of() : m;
        } catch (Exception ex) {
            return Map.of();
        }
    }

    @Override
    public long getCursor(String cursorKey) {
        List<Long> rows = db.jdbc().query("SELECT through_id FROM worker_cursor WHERE cursor_key = :k",
            Map.of("k", cursorKey), (rs, i) -> rs.getLong(1));
        return rows.isEmpty() ? 0L : rows.get(0);
    }

    @Override
    public void setCursor(String cursorKey, long throughId) {
        db.jdbc().update(
            "INSERT INTO worker_cursor (cursor_key, through_id) VALUES (:k, :id) "
                + "ON DUPLICATE KEY UPDATE through_id = GREATEST(through_id, VALUES(through_id))",
            Map.of("k", cursorKey, "id", throughId));
    }

    @Override
    public List<Map<String, Object>> fetchStableVibPacketsAfter(long cursorId, int stableWindowS, int limit) {
        return db.jdbc().queryForList(
            "SELECT id, mac, sensor_type, axis, set_key, "
                + "TIMESTAMPDIFF(MICROSECOND, inserted_at, NOW(3)) / 1000000.0 AS age_s FROM packet "
                + "WHERE id > :cid AND sensor_type IN ('PIEZO', 'ADXL') "
                + "AND inserted_at < DATE_SUB(NOW(3), INTERVAL :win SECOND) ORDER BY id ASC LIMIT :lim",
            Map.of("cid", cursorId, "win", Math.max(0, stableWindowS), "lim", limit));
    }

    @Override
    public Map<String, Object> loadPacket(long id) {
        List<Map<String, Object>> rows = db.jdbc().queryForList(
            "SELECT " + DSP_COLUMNS + " FROM packet WHERE id = :id", Map.of("id", id));
        return rows.isEmpty() ? null : rows.get(0);
    }

    @Override
    public List<Map<String, Object>> loadSetPackets(String mac, String setKey) {
        return db.jdbc().queryForList(
            "SELECT " + DSP_COLUMNS + " FROM packet WHERE set_key = :k AND mac = :mac AND sensor_type = 'ADXL' ORDER BY id ASC",
            Map.of("k", setKey, "mac", mac));
    }

    @Override
    public Target findTarget(String mac, String sensorType) {
        List<Target> rows = db.jdbc().query(
            "SELECT dam.mac, dam.sensor_type, TRIM(COALESCE(d.display_name, '')) <> '' AS named, dam.auto_infer_enabled, "
                + "m.id, m.name, m.file_key, m.threshold, m.status, m.preprocess_config "
                + "FROM device_active_model dam JOIN ai_model m ON m.id = dam.model_id "
                + "JOIN device d ON d.mac = dam.mac WHERE dam.mac = :mac AND dam.sensor_type = :t",
            Map.of("mac", mac, "t", sensorType),
            (rs, i) -> {
                Object th = rs.getObject("threshold");
                return new Target(rs.getString("mac"), rs.getString("sensor_type"), rs.getBoolean("named"),
                    rs.getBoolean("auto_infer_enabled"), rs.getLong("id"), rs.getString("name"), rs.getString("file_key"),
                    th == null ? null : ((Number) th).doubleValue(), rs.getString("status"), rs.getString("preprocess_config"));
            });
        return rows.isEmpty() ? null : rows.get(0);
    }

    @Override
    public long recordAutoInfer(long packetId, String setKey, Target t, double score, boolean anomaly, String detailJson) {
        Long id = db.tx().execute(status -> {
            KeyHolder kh = new GeneratedKeyHolder();
            MapSqlParameterSource p = new MapSqlParameterSource()
                .addValue("pid", packetId)
                .addValue("sk", setKey)
                .addValue("mid", t.modelId())
                .addValue("mname", t.modelName())
                .addValue("mac", t.mac())
                .addValue("score", score)
                .addValue("th", t.threshold())
                .addValue("anom", anomaly)
                .addValue("detail", detailJson);
            db.jdbc().update(
                "INSERT INTO ai_infer (packet_id, set_key, model_id, sensor_domain, model_name, mac, source, score, threshold, "
                    + "anomaly, detail_json, created_by) "
                    + "VALUES (:pid, :sk, :mid, 'vibration', :mname, :mac, 'auto', :score, :th, :anom, :detail, NULL)",
                p, kh, new String[] {"id"});
            long inferId = kh.getKey().longValue();
            db.jdbc().update("UPDATE device SET last_vib_infer_id = :iid WHERE mac = :mac", Map.of("iid", inferId, "mac", t.mac()));
            return inferId;
        });
        return id == null ? 0L : id;
    }
}
