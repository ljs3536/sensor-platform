package com.sensorplatform.jobs;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sensorplatform.client.InternalApiClient;
import com.sensorplatform.config.JobProperties;
import com.sensorplatform.jobs.retention.JdbcRetentionStore;
import com.sensorplatform.jobs.retention.RetentionJob;
import com.sensorplatform.jobs.site.AlertNotifier;
import com.sensorplatform.jobs.site.JdbcSiteWatchStore;
import com.sensorplatform.jobs.site.SiteWatchJob;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/**
 * Phase B 백그라운드 작업 구성(통합-설계-보완사항 3.3 "작업별 전용 실행기").
 * <p>
 * 작업마다 스레드 1개짜리 전용 스케줄러를 둔다. 보관 삭제가 오래 걸려도 현장 감시 주기가 밀리지 않고,
 * 둘 다 웹 요청 스레드·커넥션 풀과 분리된다({@link JobDatabase}). 이후 Phase D의 통계·자동 추론 작업도
 * 같은 방식으로 스케줄러를 하나씩 추가한다.
 * <p>
 * 작업은 {@code ApplicationReadyEvent} 뒤에 시작한다(Flyway 마이그레이션이 끝난 뒤).
 */
@Configuration
public class JobsConfig {

    private static final Logger log = LoggerFactory.getLogger(JobsConfig.class);
    /** 보관 작업 확인 주기(Python과 같은 60초). */
    static final Duration RETENTION_TICK = Duration.ofSeconds(60);

    private final AtomicBoolean stopping = new AtomicBoolean(false);

    private static ThreadPoolTaskScheduler singleThread(String prefix) {
        ThreadPoolTaskScheduler s = new ThreadPoolTaskScheduler();
        s.setPoolSize(1);
        s.setThreadNamePrefix(prefix);
        s.setDaemon(true);
        s.setWaitForTasksToCompleteOnShutdown(true);
        s.setAwaitTerminationSeconds(10);
        // 작업이 예외로 끝나도 다음 주기는 계속 돈다(각 작업이 예외를 먼저 잡지만 이중 안전장치).
        s.setErrorHandler(t -> log.warn("job error ({}): {}", prefix, t.toString()));
        return s;
    }

    @Bean(name = "siteWatchTaskScheduler")
    public ThreadPoolTaskScheduler siteWatchTaskScheduler() {
        return singleThread("job-site-watch-");
    }

    @Bean(name = "retentionTaskScheduler")
    public ThreadPoolTaskScheduler retentionTaskScheduler() {
        return singleThread("job-retention-");
    }

    @Bean
    public Clock jobClock() {
        return Clock.systemDefaultZone(); // 메인에서 Asia/Seoul로 고정
    }

    @Bean
    public SiteWatchJob siteWatchJob(JdbcSiteWatchStore store, InternalApiClient internal, JobDatabase db,
                                     ObjectMapper mapper, JobProperties props, Clock jobClock) {
        List<AlertNotifier> notifiers = new ArrayList<>();
        notifiers.add(new AlertNotifier.LogAlertNotifier());
        if (!props.getAlertWebhookUrl().isEmpty()) {
            notifiers.add(new AlertNotifier.WebhookAlertNotifier(props.getAlertWebhookUrl(), mapper));
        }
        WorkerHeartbeat hb = new WorkerHeartbeat(WorkerHeartbeat.jdbcSink(db), mapper, "site_watch",
                props.getSiteWatchIntervalS(), 0, System::currentTimeMillis);
        return new SiteWatchJob(store, () -> receiverConnected(internal), notifiers, hb, JobLock.mariadb(db),
                jobClock, props.getSiteHistoryKeepDays());
    }

    @Bean
    public RetentionJob retentionJob(JdbcRetentionStore store, JobDatabase db, ObjectMapper mapper,
                                     JobProperties props, Clock jobClock) {
        WorkerHeartbeat hb = new WorkerHeartbeat(WorkerHeartbeat.jdbcSink(db), mapper, "retention",
                RETENTION_TICK.toSeconds(), Duration.ofMinutes(5).toMillis(), System::currentTimeMillis);
        return new RetentionJob(store, hb, JobLock.mariadb(db), jobClock, props.getRetentionRunHour(),
                props.getRetentionBatchSize(), stopping::get, Thread::sleep);
    }

    /** ingestor {@code /health/ready}의 {@code mqtt_connected}. 응답이 없으면 끊긴 것으로 본다. */
    static boolean receiverConnected(InternalApiClient internal) {
        Map<String, Object> ready = internal.probeReady(false, Duration.ofSeconds(3));
        return Boolean.TRUE.equals(ready.get("mqtt_connected"));
    }

    /** 활성화된 작업만 등록한다. 첫 실행은 한 주기 뒤(Python 워커와 같음). */
    @EventListener(ApplicationReadyEvent.class)
    public void startJobs(ApplicationReadyEvent event) {
        var ctx = event.getApplicationContext();
        JobProperties props = ctx.getBean(JobProperties.class);
        if (props.isSiteWatchEnabled()) {
            SiteWatchJob job = ctx.getBean(SiteWatchJob.class);
            ThreadPoolTaskScheduler s = ctx.getBean("siteWatchTaskScheduler", ThreadPoolTaskScheduler.class);
            Duration interval = Duration.ofMillis(Math.round(props.getSiteWatchIntervalS() * 1000));
            s.execute(job::starting);
            s.scheduleWithFixedDelay(job::runCycle, Instant.now().plus(interval), interval);
            log.info("SiteWatchScheduler started (interval={}s)", props.getSiteWatchIntervalS());
        } else {
            log.info("SiteWatchScheduler disabled (SITE_WATCH_ENABLED=false)");
        }
        if (props.isRetentionEnabled()) {
            RetentionJob job = ctx.getBean(RetentionJob.class);
            ThreadPoolTaskScheduler s = ctx.getBean("retentionTaskScheduler", ThreadPoolTaskScheduler.class);
            s.execute(job::starting);
            s.scheduleWithFixedDelay(job::tick, Instant.now().plus(RETENTION_TICK), RETENTION_TICK);
            log.info("RetentionScheduler started (daily at {}:00 KST)", props.getRetentionRunHour());
        } else {
            log.info("RetentionScheduler disabled (RETENTION_ENABLED=false)");
        }
    }

    /** 종료 시 보관 삭제 반복을 다음 배치 전에 멈춘다. */
    @EventListener(ContextClosedEvent.class)
    public void onClose() {
        stopping.set(true);
    }
}
