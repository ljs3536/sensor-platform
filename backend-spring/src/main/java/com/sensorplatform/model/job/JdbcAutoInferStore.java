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
 * {@link JobDatabase} 기반 {@link AutoInferStore} 구현체.
 */
@Component
public class JdbcAutoInferStore implements AutoInferStore {

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private final JobDatabase db;
    private final ObjectMapper mapper;

    public JdbcAutoInferStore(JobDatabase db, ObjectMapper mapper) {
        this.db = db;
        this.mapper = mapper;
    }

    @Override
    public boolean isGloballyEnabled() {
        List<String> rows = db.jdbc().query(
            "SELECT value FROM app_setting WHERE `key` = 'auto_infer'",
            Map.of(),
            (rs, i) -> rs.getString(1)
        );
        if (rows.isEmpty() || rows.get(0) == null) return true;
        try {
            Map<String, Object> m = mapper.readValue(rows.get(0), MAP_TYPE);
            Object v = m == null ? null : m.get("enabled");
            return v == null || Boolean.TRUE.equals(v) || "true".equalsIgnoreCase(String.valueOf(v));
        } catch (Exception ex) {
            return true;
        }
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
    public List<Map<String, Object>> fetchStablePacketsAfter(long cursorId, int stableWindowS, int limit) {
        return db.jdbc().queryForList(
            "SELECT id, mac, sensor_type, sensor_data_hex FROM packet "
                + "WHERE id > :cid AND inserted_at < DATE_SUB(NOW(3), INTERVAL :win SECOND) "
                + "ORDER BY id ASC LIMIT :lim",
            Map.of("cid", cursorId, "win", Math.max(0, stableWindowS), "lim", limit)
        );
    }

    @Override
    public DeviceTarget findDevice(String mac) {
        List<DeviceTarget> rows = db.jdbc().query(
            "SELECT mac, display_name, auto_infer_enabled, active_model_id FROM device WHERE mac = :mac",
            Map.of("mac", mac),
            (rs, i) -> {
                Object am = rs.getObject("active_model_id");
                return new DeviceTarget(
                    rs.getString("mac"),
                    rs.getString("display_name"),
                    rs.getBoolean("auto_infer_enabled"),
                    am == null ? null : ((Number) am).longValue()
                );
            }
        );
        return rows.isEmpty() ? null : rows.get(0);
    }

    @Override
    public ModelRef findModelById(long id) {
        List<ModelRef> rows = db.jdbc().query(
            "SELECT id, name, file_key, threshold, status FROM ai_model WHERE id = :id",
            Map.of("id", id),
            (rs, i) -> {
                Object th = rs.getObject("threshold");
                return new ModelRef(
                    rs.getLong("id"),
                    rs.getString("name"),
                    rs.getString("file_key"),
                    th == null ? null : ((Number) th).doubleValue(),
                    rs.getString("status")
                );
            }
        );
        return rows.isEmpty() ? null : rows.get(0);
    }

    @Override
    public ModelRef findDefaultModel() {
        List<ModelRef> rows = db.jdbc().query(
            "SELECT id, name, file_key, threshold, status FROM ai_model WHERE file_key = 'default' LIMIT 1",
            Map.of(),
            (rs, i) -> {
                Object th = rs.getObject("threshold");
                return new ModelRef(
                    rs.getLong("id"),
                    rs.getString("name"),
                    rs.getString("file_key"),
                    th == null ? null : ((Number) th).doubleValue(),
                    rs.getString("status")
                );
            }
        );
        return rows.isEmpty() ? null : rows.get(0);
    }

    @Override
    public long recordAutoInfer(long packetId, ModelRef model, String mac, double score, boolean anomaly) {
        Long id = db.tx().execute(status -> {
            KeyHolder kh = new GeneratedKeyHolder();
            MapSqlParameterSource p = new MapSqlParameterSource()
                .addValue("pid", packetId)
                .addValue("mid", model.id())
                .addValue("mname", model.name())
                .addValue("mac", mac)
                .addValue("score", score)
                .addValue("th", model.threshold())
                .addValue("anom", anomaly);
            db.jdbc().update(
                "INSERT INTO ai_infer (packet_id, model_id, model_name, mac, source, score, threshold, anomaly, created_by) "
                    + "VALUES (:pid, :mid, :mname, :mac, 'auto', :score, :th, :anom, NULL)",
                p, kh
            );
            long inferId = kh.getKey().longValue();
            db.jdbc().update("UPDATE device SET last_auto_infer_id = :iid WHERE mac = :mac", Map.of("iid", inferId, "mac", mac));
            return inferId;
        });
        return id == null ? 0L : id;
    }
}
