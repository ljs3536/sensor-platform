package com.sensorplatform.common.job;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.InetAddress;
import java.util.Map;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 작업 1개의 생존 신호({@code worker_heartbeat} 1행). Python {@code app/workers/heartbeat.py}와 같은 규칙이다.
 * <ul>
 *   <li>시각은 DB 시계 {@code NOW(3)}로 쓴다. 경과 판정({@code SiteService.watcherHealth})도 DB 시계라 시계 차이에 안전.</li>
 *   <li>{@code minGapMillis} 안에 같은 상태로 다시 부르면 건너뛴다(잦은 루프용). {@code force}면 항상 쓴다.</li>
 *   <li>신호 기록 실패는 작업을 멈추지 않도록 경고 로그만 남긴다.</li>
 * </ul>
 */
public class WorkerHeartbeat {

    private static final Logger log = LoggerFactory.getLogger(WorkerHeartbeat.class);

    /** 신호 기록 대상. 운영은 {@link #jdbcSink}, 단위 테스트는 메모리 구현. */
    @FunctionalInterface
    public interface Sink {
        void write(String name, int intervalS, String status, String detailJson, String host);
    }

    private final Sink sink;
    private final ObjectMapper mapper;
    private final String name;
    private final int intervalS;
    private final String host;
    private final long minGapMillis;
    private final LongSupplier clockMillis;
    private long lastAt = Long.MIN_VALUE / 2;
    private String lastStatus = "";

    public WorkerHeartbeat(Sink sink, ObjectMapper mapper, String name, double intervalS, long minGapMillis, LongSupplier clockMillis) {
        this.sink = sink;
        this.mapper = mapper;
        this.name = name;
        this.intervalS = (int) Math.max(1, Math.round(intervalS));
        this.host = processLabel();
        this.minGapMillis = Math.max(0, minGapMillis);
        this.clockMillis = clockMillis;
    }

    /** 신호를 쓴 프로세스 표시(호스트명:spring). 웹/작업 분리 시 어느 컨테이너가 살아 있는지 구분용. */
    static String processLabel() {
        String host = System.getenv("HOSTNAME");
        if (host == null || host.isBlank()) {
            try {
                host = InetAddress.getLocalHost().getHostName();
            } catch (Exception ex) {
                host = "unknown";
            }
        }
        String label = host + ":spring";
        return label.length() > 64 ? label.substring(0, 64) : label;
    }

    public void beat(String status, Map<String, Object> detail, boolean force) {
        long now = clockMillis.getAsLong();
        synchronized (this) {
            if (!force && status.equals(lastStatus) && now - lastAt < minGapMillis) return;
            lastAt = now;
            lastStatus = status;
        }
        try {
            String json = detail == null ? null : mapper.writeValueAsString(detail);
            sink.write(name, intervalS, status.length() > 20 ? status.substring(0, 20) : status, json, host);
        } catch (Exception ex) {
            log.warn("heartbeat({}) write failed: {}", name, ex.toString());
        }
    }

    public String name() {
        return name;
    }

    /** {@code worker_heartbeat} UPSERT. */
    public static Sink jdbcSink(JobDatabase db) {
        return (name, intervalS, status, detailJson, host) -> db.jdbc().getJdbcTemplate().update(
                """
                INSERT INTO worker_heartbeat (name, beat_at, interval_s, status, detail, host)
                VALUES (?, NOW(3), ?, ?, ?, ?)
                ON DUPLICATE KEY UPDATE beat_at = NOW(3), interval_s = VALUES(interval_s),
                    status = VALUES(status), detail = VALUES(detail), host = VALUES(host)
                """,
                name, intervalS, status, detailJson, host);
    }
}
