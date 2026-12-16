package com.sensorplatform.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * 백그라운드 작업({@code app.jobs.*}) 설정. Phase B에서 Python {@code sensor-compute-ai}로부터 옮겨 온
 * 현장 상태 감시({@code site_watch})와 원본 패킷 보관 삭제({@code retention}) 작업을 켜고 끈다.
 * <p>
 * 과도기 이중 실행 방지(통합-설계-보완사항 8장): 같은 작업을 Python 워커와 동시에 켜지 않는다.
 * Spring 쪽을 기본 ON, compute 쪽을 기본 OFF로 두고, 되돌릴 때만 양쪽 플래그를 바꾼다.
 * 혹시 둘 다 켜져도 작업 1회 실행마다 MariaDB 이름 잠금을 잡으므로 같은 시각에 두 곳이 동시에 쓰지는 않는다.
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
    private int dbPoolSize = 4;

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
}
