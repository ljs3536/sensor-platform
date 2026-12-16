package com.sensorplatform.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * {@code application.yml}의 {@code app.*} 외부 설정을 바인딩하는 설정 프로퍼티 클래스.
 * <p>
 * 내부 마이크로서비스(Ingestor, Compute-AI) 접속 주소와 공유 토큰, 현장 도면 저장 디렉터리,
 * 초기 관리자 계정 시딩 정보, 로그인 실패 계정 잠금 정책을 관리한다.
 */
@Configuration
@ConfigurationProperties(prefix = "app")
public class AppProperties {

    /** 내부 서비스 간 인증에 사용하는 공유 비밀 토큰({@code X-Internal-Token}). */
    private String internalToken = "dev-internal-token-change-me";
    /** {@code sensor-ingestor} 내부 HTTP 베이스 URL. */
    private String ingestorUrl = "http://ingestor:8100";
    /** {@code sensor-compute-ai} 내부 HTTP 베이스 URL. */
    private String computeAiUrl = "http://compute-ai:8000";
    /** 현장 평면도·사진 등 업로드 파일이 저장되는 로컬 루트 디렉터리 경로. */
    private String siteFilesDir = "/data/site_files";
    /** 최초 기동 시 시딩할 기본 관리자 아이디. */
    private String initAdminUsername = "admin";
    /** 최초 기동 시 시딩할 기본 관리자 초기 비밀번호. */
    private String initAdminPassword = "admin1234!";
    /** 최초 기동 시 시딩할 기본 관리자 표시 이름. */
    private String initAdminDisplayName = "시스템 관리자";
    /** 연속 로그인 실패 허용 횟수(초과 시 계정 일시 잠금). */
    private int lockoutMaxFailures = 5;
    /** 로그인 실패 누적 시 계정 잠금 유지 시간(분). */
    private int lockoutMinutes = 15;
    /** Phase D 신호 계산 엔진: java(기본) | shadow(compute 응답 + Java 병행 비교) | compute(되돌림). */
    private String dspEngine = "java";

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

    public String getDspEngine() { return dspEngine; }
    public void setDspEngine(String dspEngine) { this.dspEngine = dspEngine; }

    public int getLockoutMinutes() { return lockoutMinutes; }
    public void setLockoutMinutes(int lockoutMinutes) { this.lockoutMinutes = lockoutMinutes; }
}
