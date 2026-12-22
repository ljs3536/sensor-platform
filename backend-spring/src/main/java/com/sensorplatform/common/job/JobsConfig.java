package com.sensorplatform.common.job;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sensorplatform.common.client.InternalApiClient;
import com.sensorplatform.common.config.JobProperties;
import com.sensorplatform.model.job.AutoInferJob;
import com.sensorplatform.model.job.JdbcAutoInferStore;
import com.sensorplatform.model.job.JdbcVibAutoInferStore;
import com.sensorplatform.model.job.VibAutoInferJob;
import com.sensorplatform.model.service.ModelService;
import com.sensorplatform.model.service.VibModelService;
import com.sensorplatform.site.event.SiteRecheckRequested;
import com.sensorplatform.site.job.AlertNotifier;
import com.sensorplatform.site.job.JdbcSiteWatchStore;
import com.sensorplatform.site.job.SiteWatchJob;
import com.sensorplatform.stats.job.JdbcStatsStore;
import com.sensorplatform.stats.job.StatsJob;
import com.sensorplatform.system.job.JdbcRetentionStore;
import com.sensorplatform.system.job.RetentionJob;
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
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpMethod;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * Phase B·D 백그라운드 작업 구성(통합-설계-보완사항 3.3 "작업별 전용 실행기").
 * <p>
 * 작업마다 스레드 1개짜리 전용 스케줄러({@code site_watch}, {@code retention}, {@code stats}, {@code auto_infer},
 * {@code train_sync})를 둔다. 모든 작업은 웹 요청 스레드·커넥션 풀과 분리된 {@link JobDatabase}를 사용한다.
 */
@Configuration
public class JobsConfig {

    private static final Logger log = LoggerFactory.getLogger(JobsConfig.class);
    static final Duration RETENTION_TICK = Duration.ofSeconds(60);
    static final Duration TRAIN_SYNC_TICK = Duration.ofSeconds(3);

    private final AtomicBoolean stopping = new AtomicBoolean(false);
    private volatile StatsJob statsJobRef;
    private volatile SiteWatchJob siteWatchJobRef;

    private static ThreadPoolTaskScheduler singleThread(String prefix) {
        ThreadPoolTaskScheduler s = new ThreadPoolTaskScheduler();
        s.setPoolSize(1);
        s.setThreadNamePrefix(prefix);
        s.setDaemon(true);
        s.setWaitForTasksToCompleteOnShutdown(true);
        s.setAwaitTerminationSeconds(10);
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

    @Bean(name = "statsTaskScheduler")
    public ThreadPoolTaskScheduler statsTaskScheduler() {
        return singleThread("job-stats-");
    }

    @Bean(name = "autoInferTaskScheduler")
    public ThreadPoolTaskScheduler autoInferTaskScheduler() {
        return singleThread("job-auto-infer-");
    }

    @Bean(name = "vibAutoInferTaskScheduler")
    public ThreadPoolTaskScheduler vibAutoInferTaskScheduler() {
        return singleThread("job-auto-infer-vib-");
    }

    @Bean(name = "trainSyncTaskScheduler")
    public ThreadPoolTaskScheduler trainSyncTaskScheduler() {
        return singleThread("job-train-sync-");
    }

    @Bean
    public Clock jobClock() {
        return Clock.systemDefaultZone();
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
        SiteWatchJob job = new SiteWatchJob(store, () -> receiverConnected(internal), notifiers, hb, JobLock.mariadb(db),
                jobClock, props.getSiteHistoryKeepDays());
        this.siteWatchJobRef = job;
        return job;
    }

    @Bean
    public RetentionJob retentionJob(JdbcRetentionStore store, JobDatabase db, ObjectMapper mapper,
                                     JobProperties props, Clock jobClock) {
        WorkerHeartbeat hb = new WorkerHeartbeat(WorkerHeartbeat.jdbcSink(db), mapper, "retention",
                RETENTION_TICK.toSeconds(), Duration.ofMinutes(5).toMillis(), System::currentTimeMillis);
        return new RetentionJob(store, hb, JobLock.mariadb(db), jobClock, props.getRetentionRunHour(),
                props.getRetentionBatchSize(), stopping::get, Thread::sleep);
    }

    @Bean
    public StatsJob statsJob(JdbcStatsStore store, JobDatabase db, ObjectMapper mapper,
                             JobProperties props, Clock jobClock, ApplicationEventPublisher events) {
        WorkerHeartbeat hb = new WorkerHeartbeat(WorkerHeartbeat.jdbcSink(db), mapper, "stats",
                props.getStatsPollS(), 0, System::currentTimeMillis);
        WorkerHeartbeat rbhb = new WorkerHeartbeat(WorkerHeartbeat.jdbcSink(db), mapper, "stats_rebuild",
                props.getStatsPollS(), 0, System::currentTimeMillis);
        StatsJob job = new StatsJob(store, hb, rbhb, JobLock.mariadb(db), jobClock, props.getStableWindowS(), stopping::get,
                () -> events.publishEvent(new SiteRecheckRequested("stats.vibration")));
        this.statsJobRef = job;
        return job;
    }

    @Bean
    public AutoInferJob autoInferJob(JdbcAutoInferStore store, InternalApiClient internal, JobDatabase db,
                                     ObjectMapper mapper, JobProperties props, ApplicationEventPublisher events) {
        WorkerHeartbeat hb = new WorkerHeartbeat(WorkerHeartbeat.jdbcSink(db), mapper, "auto_infer",
                Math.max(5.0, props.getAutoInferPollS()), Duration.ofSeconds(15).toMillis(), System::currentTimeMillis);
        AutoInferJob.InferClient client = (fileKey, features) -> {
            Map<String, Object> res = internal.callCompute(
                HttpMethod.POST, "/internal/ai/infer",
                Map.of("fileKey", fileKey, "features", features),
                Duration.ofSeconds(60)
            );
            Object sc = res.get("score");
            if (!(sc instanceof Number n)) {
                throw new IllegalStateException("AI 추론 응답에 score가 없습니다");
            }
            return n.doubleValue();
        };
        return new AutoInferJob(store, client, hb, JobLock.mariadb(db), props.getStableWindowS(),
                props.getAutoInferBatchSize(), props.getAutoInferRateLimitHz(), stopping::get, Thread::sleep,
                () -> events.publishEvent(new SiteRecheckRequested("ai.ultrasonic")));
    }

    /** Phase E 진동 자동 추론(PIEZO 패킷 · ADXL 세트). 초음파 자동 추론과 같은 스위치·주기·속도 제한을 쓴다. */
    @Bean
    public VibAutoInferJob vibAutoInferJob(JdbcVibAutoInferStore store, InternalApiClient internal, JobDatabase db,
                                           ObjectMapper mapper, JobProperties props, ApplicationEventPublisher events) {
        WorkerHeartbeat hb = new WorkerHeartbeat(WorkerHeartbeat.jdbcSink(db), mapper, "auto_infer_vib",
                Math.max(5.0, props.getAutoInferPollS()), Duration.ofSeconds(15).toMillis(), System::currentTimeMillis);
        VibAutoInferJob.InferClient client = (fileKey, features) -> VibModelService.callInfer(internal, fileKey, features);
        return new VibAutoInferJob(store, client, hb, JobLock.mariadb(db), mapper, props.getStableWindowS(),
                props.getAutoInferBatchSize(), props.getAutoInferRateLimitHz(), stopping::get, Thread::sleep,
                () -> events.publishEvent(new SiteRecheckRequested("ai.vibration")));
    }

    static boolean receiverConnected(InternalApiClient internal) {
        Map<String, Object> ready = internal.probeReady(false, Duration.ofSeconds(3));
        return Boolean.TRUE.equals(ready.get("mqtt_connected"));
    }

    /** 활성화된 백그라운드 작업을 기동한다(Flyway 완료 후). */
    @EventListener(ApplicationReadyEvent.class)
    public void startJobs(ApplicationReadyEvent event) {
        var ctx = event.getApplicationContext();
        JobProperties props = ctx.getBean(JobProperties.class);

        if (props.isSiteWatchEnabled()) {
            SiteWatchJob job = ctx.getBean(SiteWatchJob.class);
            ThreadPoolTaskScheduler s = ctx.getBean("siteWatchTaskScheduler", ThreadPoolTaskScheduler.class);
            Duration interval = Duration.ofMillis(Math.round(props.getSiteWatchIntervalS() * 1000));
            job.enableRecheck((task, delayMs) -> {
                if (delayMs <= 0) s.execute(task);
                else s.schedule(task, Instant.now().plusMillis(delayMs));
            });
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

        if (props.isStatsEnabled()) {
            StatsJob job = ctx.getBean(StatsJob.class);
            ThreadPoolTaskScheduler s = ctx.getBean("statsTaskScheduler", ThreadPoolTaskScheduler.class);
            Duration interval = Duration.ofMillis(Math.round(props.getStatsPollS() * 1000));
            s.execute(job::starting);
            s.scheduleWithFixedDelay(job::runCycle, Instant.now().plus(Duration.ofSeconds(5)), interval);
            log.info("StatsScheduler started (interval={}s)", props.getStatsPollS());
        } else {
            log.info("StatsScheduler disabled (STATS_ENABLED=false)");
        }

        if (props.isAutoInferEnabled()) {
            AutoInferJob job = ctx.getBean(AutoInferJob.class);
            ThreadPoolTaskScheduler s = ctx.getBean("autoInferTaskScheduler", ThreadPoolTaskScheduler.class);
            Duration interval = Duration.ofMillis(Math.round(props.getAutoInferPollS() * 1000));
            s.execute(job::starting);
            s.scheduleWithFixedDelay(job::runCycle, Instant.now().plus(Duration.ofSeconds(5)), interval);
            log.info("AutoInferScheduler started (interval={}s, rateLimit={}/s)",
                props.getAutoInferPollS(), props.getAutoInferRateLimitHz());

            VibAutoInferJob vjob = ctx.getBean(VibAutoInferJob.class);
            ThreadPoolTaskScheduler vs = ctx.getBean("vibAutoInferTaskScheduler", ThreadPoolTaskScheduler.class);
            vs.execute(vjob::starting);
            vs.scheduleWithFixedDelay(vjob::runCycle, Instant.now().plus(Duration.ofSeconds(7)), interval);
            log.info("VibAutoInferScheduler started (interval={}s)", props.getAutoInferPollS());
        } else {
            log.info("AutoInferScheduler disabled (AUTO_INFER_ENABLED=false)");
        }

        // 기동 시 고아 학습 행/모델 파일 정리 + 3초 주기 학습 완료 상태 동기화
        ModelService modelService = ctx.getBean(ModelService.class);
        ThreadPoolTaskScheduler sync = ctx.getBean("trainSyncTaskScheduler", ThreadPoolTaskScheduler.class);
        sync.execute(modelService::reconcileOrphansOnStartup);
        sync.scheduleWithFixedDelay(modelService::syncAllTrainingModels, Instant.now().plus(TRAIN_SYNC_TICK), TRAIN_SYNC_TICK);
    }

    /** 현장 상태에 영향을 주는 변경(커밋 뒤)이 생기면 감시 작업 즉시 재판정을 요청한다. */
    @TransactionalEventListener(fallbackExecution = true)
    public void onSiteRecheckRequested(SiteRecheckRequested event) {
        if (stopping.get()) return;
        SiteWatchJob job = this.siteWatchJobRef;
        if (job != null) {
            job.requestRecheck(event.minDelayMs());
        }
    }

    @EventListener(ContextClosedEvent.class)
    public void onClose() {
        stopping.set(true);
        if (siteWatchJobRef != null) {
            siteWatchJobRef.disableRecheck();
        }
        if (statsJobRef != null) {
            statsJobRef.shutdown();
        }
    }
}
