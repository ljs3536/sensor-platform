package com.sensorplatform.site.event;

/**
 * 현장 상태({@code site_state}) 즉시 재판정 요청 이벤트.
 * <p>
 * 진동 통계 갱신·부분 재집계, 초음파/진동 자동 추론 완료, SRSS 한계·장치 설정 변경,
 * 비정상 연결 센서 패킷·설정·브로커 이벤트 수신 시 발행한다.
 */
public record SiteRecheckRequested(String reason, long minDelayMs) {

    /**
     * 실시간 이벤트(ingestor)는 DB 저장보다 먼저 도착한다. 이 이벤트로 바로 판정하면 아직 저장되지 않은
     * 패킷을 못 보고 예전 상태로 남으므로, 그 경우에는 이만큼 기다렸다가 판정한다.
     */
    public static final long LIVE_EVENT_DELAY_MS = 1_500L;

    public SiteRecheckRequested {
        reason = reason == null ? "" : reason;
        minDelayMs = Math.max(0L, minDelayMs);
    }

    public SiteRecheckRequested(String reason) {
        this(reason, 0L);
    }

    public SiteRecheckRequested() {
        this("", 0L);
    }
}
