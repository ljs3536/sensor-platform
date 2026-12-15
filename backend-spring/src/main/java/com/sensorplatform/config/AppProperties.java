package com.sensorplatform.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

@Configuration
@ConfigurationProperties(prefix = "app")
public class AppProperties {

    private String internalToken = "dev-internal-token-change-me";
    private String ingestorUrl = "http://ingestor:8100";
    private String computeAiUrl = "http://compute-ai:8000";
    private String siteFilesDir = "/data/site_files";
    private String initAdminUsername = "admin";
    private String initAdminPassword = "admin1234!";
    private String initAdminDisplayName = "시스템 관리자";
    private int lockoutMaxFailures = 5;
    private int lockoutMinutes = 15;

    public String getInternalToken() { return internalToken; }
    public void setInternalToken(String internalToken) { this.internalToken = internalToken; }

    public String getIngestorUrl() { return ingestorUrl; }
    public void setIngestorUrl(String ingestorUrl) { this.ingestorUrl = ingestorUrl; }

    public String getComputeAiUrl() { return computeAiUrl; }
    public void setComputeAiUrl(String computeAiUrl) { this.computeAiUrl = computeAiUrl; }

    public String getSiteFilesDir() { return siteFilesDir; }
    public void setSiteFilesDir(String siteFilesDir) { this.siteFilesDir = siteFilesDir; }

    public String getInitAdminUsername() { return initAdminUsername; }
    public void setInitAdminUsername(String initAdminUsername) { this.initAdminUsername = initAdminUsername; }

    public String getInitAdminPassword() { return initAdminPassword; }
    public void setInitAdminPassword(String initAdminPassword) { this.initAdminPassword = initAdminPassword; }

    public String getInitAdminDisplayName() { return initAdminDisplayName; }
    public void setInitAdminDisplayName(String initAdminDisplayName) { this.initAdminDisplayName = initAdminDisplayName; }

    public int getLockoutMaxFailures() { return lockoutMaxFailures; }
    public void setLockoutMaxFailures(int lockoutMaxFailures) { this.lockoutMaxFailures = lockoutMaxFailures; }

    public int getLockoutMinutes() { return lockoutMinutes; }
    public void setLockoutMinutes(int lockoutMinutes) { this.lockoutMinutes = lockoutMinutes; }
}
