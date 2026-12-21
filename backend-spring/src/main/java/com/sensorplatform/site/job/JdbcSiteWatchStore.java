package com.sensorplatform.site.job;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sensorplatform.common.job.JobDatabase;
import com.sensorplatform.common.support.Values;
import com.sensorplatform.model.service.VibModelService;
import com.sensorplatform.site.job.SiteStateEvaluator.PacketTime;
import com.sensorplatform.site.job.SiteStateEvaluator.SensorState;
import com.sensorplatform.site.job.SiteStateEvaluator.SiteRow;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Component;

/** {@link SiteWatchStore}의 MariaDB 구현(작업 전용 커넥션 풀 사용). SQL은 Python {@code site_watch_worker}·{@code db.record_site_states}와 같다. */
@Component
public class JdbcSiteWatchStore implements SiteWatchStore {

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};
    private static final int RECENT_PACKETS = 120;

    private final JobDatabase db;
    private final ObjectMapper mapper;

    public JdbcSiteWatchStore(JobDatabase db, ObjectMapper mapper) {
        this.db = db;
        this.mapper = mapper;
    }

    @Override
    public List<SiteRow> fetchSiteRows() {
        JdbcTemplate jdbc = db.jdbc().getJdbcTemplate();
        List<Map<String, Object>> rows = jdbc.queryForList(
                """
                SELECT d.mac, d.display_name, d.last_at, d.last_sensor,
                       sc.payload AS config_payload,
                       sl.limit_mm_s, sl.good_mm_s, sl.caution_mm_s,
                       m.srss_mms AS vibe_srss_mms,
                       ai.score AS ai_score, ai.anomaly AS ai_anomaly
                FROM device d
                LEFT JOIN sensor_config sc ON sc.mac = d.mac
                LEFT JOIN srss_limit sl    ON sl.mac = d.mac
                LEFT JOIN measurement m    ON m.id = d.last_measurement_id
                LEFT JOIN ai_infer ai      ON ai.id = d.last_auto_infer_id
                WHERE TRIM(d.display_name) <> '' AND d.visible = TRUE
                ORDER BY d.display_name ASC, d.mac ASC
                """);
        int streakLimit = vibAiStreakLimit(jdbc);
        List<SiteRow> out = new ArrayList<>(rows.size());
        for (Map<String, Object> r : rows) {
            String mac = Values.str(r.get("mac"));
            List<PacketTime> times = new ArrayList<>(jdbc.query(
                    "SELECT received_at, sensor_type, axis FROM packet WHERE mac = ? ORDER BY received_at DESC LIMIT " + RECENT_PACKETS,
                    (rs, i) -> new PacketTime(
                            Values.toLdt(rs.getObject("received_at")),
                            rs.getString("sensor_type"),
                            rs.getString("axis")),
                    mac));
            Collections.reverse(times);
            times.removeIf(t -> t.at() == null);
            out.add(new SiteRow(
                    mac,
                    Values.str(r.get("display_name")),
                    Values.toLdt(r.get("last_at")),
                    r.get("last_sensor") == null ? null : String.valueOf(r.get("last_sensor")),
                    parseConfig(r.get("config_payload")),
                    Values.toDouble(r.get("limit_mm_s")),
                    Values.toDouble(r.get("good_mm_s")),
                    Values.toDouble(r.get("caution_mm_s")),
                    Values.toDouble(r.get("vibe_srss_mms")),
                    Values.toDouble(r.get("ai_score")),
                    r.get("ai_anomaly") == null ? null : Values.bool(r.get("ai_anomaly"), false),
                    times,
                    vibAiStreak(jdbc, mac, streakLimit),
                    streakLimit));
        }
        return out;
    }

    /** {@code app_setting.auto_infer_vib.alarmStreak}(기본 2, 1~20). */
    private int vibAiStreakLimit(JdbcTemplate jdbc) {
        List<String> v = jdbc.query("SELECT value FROM app_setting WHERE `key` = 'auto_infer_vib'", (rs, i) -> rs.getString(1));
        return v.isEmpty() ? 2 : VibModelService.VibSettings.of(parseConfig(v.get(0))).alarmStreak();
    }

    /**
     * 최근 24시간 진동 자동 추론의 연속 이상 횟수(최신부터). 진동 모델이 지정·자동 추론 켜짐이 아니거나 최근 추론이 없으면 {@code null}.
     */
    private Integer vibAiStreak(JdbcTemplate jdbc, String mac, int limit) {
        Integer on = jdbc.queryForObject(
                "SELECT COUNT(*) FROM device_active_model WHERE mac = ? AND auto_infer_enabled = TRUE", Integer.class, mac);
        if (on == null || on == 0) return null;
        List<Boolean> recent = jdbc.query(
                "SELECT anomaly FROM ai_infer WHERE mac = ? AND sensor_domain = 'vibration' AND source = 'auto' "
                    + "AND created_at >= NOW(3) - INTERVAL 1 DAY ORDER BY id DESC LIMIT " + Math.max(1, limit),
                (rs, i) -> rs.getBoolean(1), mac);
        if (recent.isEmpty()) return null;
        int streak = 0;
        for (Boolean a : recent) {
            if (!Boolean.TRUE.equals(a)) break;
            streak++;
        }
        return streak;
    }

    private Map<String, Object> parseConfig(Object raw) {
        if (raw == null) return Map.of();
        try {
            Map<String, Object> m = mapper.readValue(String.valueOf(raw), MAP_TYPE);
            return m == null ? Map.of() : m;
        } catch (Exception ex) {
            return Map.of();
        }
    }

    @Override
    public List<SiteEvent> recordSiteStates(List<SensorState> states, LocalDateTime now, int keepDays) {
        String nowStr = Values.fmt(now);
        String cutoff = Values.fmt(now.minusDays(keepDays));
        return db.tx().execute(status -> {
            JdbcTemplate jdbc = db.jdbc().getJdbcTemplate();
            Map<String, String[]> current = new HashMap<>();
            jdbc.query("SELECT mac, state, link FROM site_state",
                    rs -> { current.put(rs.getString("mac"), new String[] {rs.getString("state"), rs.getString("link")}); });

            List<SiteEvent> events = new ArrayList<>();
            for (SensorState s : states) {
                String[] before = current.get(s.mac());
                String prev = before == null ? null : before[0];
                String prevLink = before == null ? null : before[1];
                switch (SiteWatchStore.Transition.of(prev, prevLink, s.state(), s.link())) {
                    case NEW -> jdbc.update(
                            "INSERT INTO site_state (mac, state, link, alarm, ai, since, checked_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
                            s.mac(), s.state(), s.link(), s.alarm(), s.ai(), nowStr, nowStr);
                    case SILENT -> jdbc.update(
                            "UPDATE site_state SET state = ?, link = ?, alarm = ?, ai = ?, checked_at = ? WHERE mac = ?",
                            s.state(), s.link(), s.alarm(), s.ai(), nowStr, s.mac());
                    case SAME -> jdbc.update(
                            "UPDATE site_state SET link = ?, alarm = ?, ai = ?, checked_at = ? WHERE mac = ?",
                            s.link(), s.alarm(), s.ai(), nowStr, s.mac());
                    case CHANGED -> {
                        jdbc.update(
                                "UPDATE site_state SET state = ?, link = ?, alarm = ?, ai = ?, since = ?, checked_at = ? WHERE mac = ?",
                                s.state(), s.link(), s.alarm(), s.ai(), nowStr, nowStr, s.mac());
                        GeneratedKeyHolder key = new GeneratedKeyHolder();
                        jdbc.update(con -> {
                            PreparedStatement ps = con.prepareStatement(
                                    "INSERT INTO site_state_history (mac, prev_state, state, link, alarm, ai, changed_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
                                    Statement.RETURN_GENERATED_KEYS);
                            ps.setString(1, s.mac());
                            ps.setString(2, prev);
                            ps.setString(3, s.state());
                            ps.setString(4, s.link());
                            ps.setString(5, s.alarm());
                            ps.setString(6, s.ai());
                            ps.setString(7, nowStr);
                            return ps;
                        }, key);
                        Number id = key.getKey();
                        events.add(new SiteEvent(id == null ? 0L : id.longValue(), s.mac(), s.name(), s.kind(),
                                prev, s.state(), s.link(), s.alarm(), nowStr, s.ai()));
                    }
                }
            }
            jdbc.update("DELETE FROM site_state_history WHERE changed_at < ?", cutoff);
            return events;
        });
    }
}
