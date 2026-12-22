package com.sensorplatform.common.job;

import com.sensorplatform.common.config.JobProperties;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.Optional;
import java.util.function.Supplier;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.boot.autoconfigure.jdbc.DataSourceProperties;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 백그라운드 작업 전용 DB 접근(작업별 커넥션 분리, 통합-아키텍처-설계안 3장 · 개발자-구현-가이드 1.6).
 * <p>
 * 웹 요청이 쓰는 기본 커넥션 풀과 별도인 작은 Hikari 풀(기본 4개)을 만든다. 작업이 몰리거나 느려져도
 * 화면 API의 커넥션을 빼앗지 않는다. 이 풀은 스프링 빈으로 노출하지 않으므로 Flyway·세션·MyBatis는
 * 계속 기본 풀을 쓴다(DataSource 자동 설정에 영향 없음).
 */
@Component
public class JobDatabase implements DisposableBean {

    private final HikariDataSource dataSource;
    private final NamedParameterJdbcTemplate jdbc;
    private final TransactionTemplate tx;

    public JobDatabase(DataSourceProperties dataSourceProperties, JobProperties jobs) {
        this.dataSource = dataSourceProperties.initializeDataSourceBuilder().type(HikariDataSource.class).build();
        dataSource.setPoolName("job-pool");
        dataSource.setMaximumPoolSize(jobs.getDbPoolSize());
        dataSource.setMinimumIdle(1);
        dataSource.setConnectionTimeout(5000);
        // 기본 풀(application.properties)과 같은 세션 시간대. DATETIME 비교·기록이 KST로 맞아야 한다.
        dataSource.setConnectionInitSql("SET time_zone='+09:00'");
        // 기동 시 DB가 아직 없어도 앱은 뜨고, 작업 첫 실행 때 연결한다.
        dataSource.setInitializationFailTimeout(-1);
        this.jdbc = new NamedParameterJdbcTemplate(dataSource);
        this.tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    }

    public NamedParameterJdbcTemplate jdbc() {
        return jdbc;
    }

    public TransactionTemplate tx() {
        return tx;
    }

    /**
     * MariaDB 이름 잠금({@code GET_LOCK})을 잡은 동안만 {@code work}를 실행한다.
     * <p>
     * 잠금 이름은 Python {@code Database._lock_name}과 같은 {@code DB이름.name}(최대 64자)이라,
     * 과도기에 compute 워커가 같은 작업을 켜 두어도 동시에 실행되지 않는다. 잠금은 이 메서드가
     * 붙잡은 커넥션 1개에 묶이고, 작업 본문은 풀의 다른 커넥션을 쓴다. 커넥션이 끊기면 잠금도 풀린다.
     *
     * @return 잠금을 못 잡았으면 비어 있음, 잡았으면 작업 결과
     */
    public <T> Optional<T> withNamedLock(String name, int waitSeconds, Supplier<T> work) {
        return jdbc.getJdbcTemplate().execute((ConnectionCallback<Optional<T>>) conn -> {
            boolean got;
            try (PreparedStatement ps = conn.prepareStatement("SELECT GET_LOCK(LEFT(CONCAT(DATABASE(), '.', ?), 64), ?)")) {
                ps.setString(1, name);
                ps.setInt(2, Math.max(0, waitSeconds));
                try (ResultSet rs = ps.executeQuery()) {
                    got = rs.next() && rs.getInt(1) == 1;
                }
            }
            if (!got) return Optional.empty();
            try {
                return Optional.ofNullable(work.get());
            } finally {
                try (PreparedStatement ps = conn.prepareStatement("SELECT RELEASE_LOCK(LEFT(CONCAT(DATABASE(), '.', ?), 64))")) {
                    ps.setString(1, name);
                    ps.executeQuery().close();
                } catch (Exception ex) {
                    // 잠금을 쥔 채 풀로 돌아가지 않도록 물리 커넥션을 버린다(끊기면 MariaDB가 잠금을 푼다).
                    dataSource.evictConnection(conn);
                }
            }
        });
    }

    /** MariaDB 이름 잠금이 현재 다른 커넥션에 의해 보유 중인지 확인한다({@code IS_USED_LOCK}). */
    public boolean isNamedLockInUse(String name) {
        Boolean used = jdbc.getJdbcTemplate().queryForObject(
            "SELECT IS_USED_LOCK(LEFT(CONCAT(DATABASE(), '.', ?), 64)) IS NOT NULL",
            Boolean.class,
            name
        );
        return Boolean.TRUE.equals(used);
    }

    @Override
    public void destroy() {
        dataSource.close();
    }
}
