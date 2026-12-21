package com.sensorplatform.common.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * 백그라운드 작업({@code app.jobs.*}) 설정.
 * 현장 상태 감시({@code site_watch}), 원본 패킷 보관 삭제({@code retention}),
 * 매시간 통계 집계({@code stats}), AI 자동 추론({@code auto_infer}) 작업을 켜고 끈다.
 * <p>
 * 다중 인스턴스 기동 시에도 작업 1회 실행마다 MariaDB 이름 잠금을 잡아 중복 실행을 방지한다.
 */
@Configuration
@ConfigurationProperties(prefix = "app.jobs")
public class JobProperties {

    /** 현장 상태 감시 작업 실행 여부({@code SITE_WATCH_ENABLED}). */
    private boolean siteWatchEnabled = true;
    /** 현장 상태 감시 주기(초, 최소 1). */
    private double siteWatchIntervalS = 60.0;
    /** {@code site_state_history} 보관 일수. */
    private int siteHistoryKeepDays = 180;
    /** {@code alarm}/{@code lost} 전이 통지용 Webhook URL(비우면 로그만). */
    private String alertWebhookUrl = "";
    /** 보관 삭제 작업 실행 여부({@code RETENTION_ENABLED}). */
    private boolean retentionEnabled = true;
    /** 보관 삭제 실행 시각(KST 시, 0~23). */
    private int retentionRunHour = 3;
    /** 보관 삭제 1회 DELETE 건수(10~10000). */
    private int retentionBatchSize = 1000;
    /** 작업 전용 DB 커넥션 풀 크기(웹 요청 풀과 분리, 통합-설계-보완사항 3.3). */
    private int dbPoolSize = 8;
    /** Phase D3 매시간 통계 집계 작업 실행 여부({@code STATS_ENABLED}). */
    private boolean statsEnabled = true;
    /** 매시간 통계 증분 폴링 주기(초). */
    private double statsPollS = 60.0;
    /** Phase D3 AI 자동 추론 작업 실행 여부({@code AUTO_INFER_ENABLED}). */
    private boolean autoInferEnabled = true;
    /** AI 자동 추론 폴링 주기(초). */
    private double autoInferPollS = 2.0;
    /** AI 자동 추론 1회 조회 배치 크기. */
    private int autoInferBatchSize = 20;
    /** AI 자동 추론 초당 최대 호출 속도 제한(Hz). */
    private double autoInferRateLimitHz = 10.0;
    /** 커서 안정구간(초, {@code inserted_at < NOW(3) - stableWindowS}). */
    private int stableWindowS = 3;

    public boolean isSiteWatchEnabled() { return siteWatchEnabled; }
    public void setSiteWatchEnabled(boolean v) { this.siteWatchEnabled = v; }

    public double getSiteWatchIntervalS() { return Math.max(1.0, siteWatchIntervalS); }
    public void setSiteWatchIntervalS(double v) { this.siteWatchIntervalS = v; }

    public int getSiteHistoryKeepDays() { return Math.max(1, siteHistoryKeepDays); }
    public void setSiteHistoryKeepDays(int v) { this.siteHistoryKeepDays = v; }

    public String getAlertWebhookUrl() { return alertWebhookUrl == null ? "" : alertWebhookUrl.trim(); }
    public void setAlertWebhookUrl(String v) { this.alertWebhookUrl = v; }

    public boolean isRetentionEnabled() { return retentionEnabled; }
    public void setRetentionEnabled(boolean v) { this.retentionEnabled = v; }

    public int getRetentionRunHour() { return Math.min(23, Math.max(0, retentionRunHour)); }
    public void setRetentionRunHour(int v) { this.retentionRunHour = v; }

    public int getRetentionBatchSize() { return Math.min(10000, Math.max(10, retentionBatchSize)); }
    public void setRetentionBatchSize(int v) { this.retentionBatchSize = v; }

    public int getDbPoolSize() { return Math.min(16, Math.max(2, dbPoolSize)); }
    public void setDbPoolSize(int v) { this.dbPoolSize = v; }

    public boolean isStatsEnabled() { return statsEnabled; }
    public void setStatsEnabled(boolean v) { this.statsEnabled = v; }

    public double getStatsPollS() { return Math.max(1.0, statsPollS); }
    public void setStatsPollS(double v) { this.statsPollS = v; }

    public boolean isAutoInferEnabled() { return autoInferEnabled; }
    public void setAutoInferEnabled(boolean v) { this.autoInferEnabled = v; }

    public double getAutoInferPollS() { return Math.max(0.2, autoInferPollS); }
    public void setAutoInferPollS(double v) { this.autoInferPollS = v; }

    public int getAutoInferBatchSize() { return Math.min(200, Math.max(1, autoInferBatchSize)); }
    public void setAutoInferBatchSize(int v) { this.autoInferBatchSize = v; }

    public double getAutoInferRateLimitHz() { return Math.max(0.1, autoInferRateLimitHz); }
    public void setAutoInferRateLimitHz(double v) { this.autoInferRateLimitHz = v; }

    public int getStableWindowS() { return Math.max(0, stableWindowS); }
    public void setStableWindowS(int v) { this.stableWindowS = v; }
}
