package com.sensorplatform.system.job;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sensorplatform.common.job.JobDatabase;
import java.util.List;
import org.springframework.stereotype.Component;

/** {@link RetentionJob.Store}의 MariaDB 구현(작업 전용 커넥션 풀). SQL은 Python {@code db.delete_expired_packets_batch}와 같다. */
@Component
public class JdbcRetentionStore implements RetentionJob.Store {

    private final JobDatabase db;
    private final ObjectMapper mapper;

    public JdbcRetentionStore(JobDatabase db, ObjectMapper mapper) {
        this.db = db;
        this.mapper = mapper;
    }

    @Override
    public Object retentionSetting() {
        List<String> rows = db.jdbc().getJdbcTemplate().queryForList(
                "SELECT value FROM app_setting WHERE `key` = 'retention_days'", String.class);
        if (rows.isEmpty() || rows.get(0) == null) return null;
        try {
            return mapper.readValue(rows.get(0), Object.class);
        } catch (Exception ex) {
            return null;
        }
    }

    /**
     * 단일 테이블 {@code DELETE … ORDER BY id LIMIT n}으로 잠금 범위를 작게 유지한다.
     * {@code ai_model_packet}이 참조하는(모델 학습에 쓰인) 패킷은 남긴다. 트랜잭션은 배치마다 따로 커밋한다.
     */
    @Override
    public int deleteExpiredBatch(int days, int limit) {
        if (days <= 0) return 0;
        Integer n = db.tx().execute(status -> db.jdbc().getJdbcTemplate().update(
                """
                DELETE FROM packet
                WHERE received_at < DATE_SUB(NOW(3), INTERVAL ? DAY)
                  AND NOT EXISTS (SELECT 1 FROM ai_model_packet amp WHERE amp.packet_id = packet.id)
                ORDER BY id ASC
                LIMIT ?
                """,
                days, limit));
        return n == null ? 0 : n;
    }
}
