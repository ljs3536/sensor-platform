package com.sensorplatform.dsp;

/** ISO 20816-3 Group 2 진동 속도 한계 기본값 (compute {@code app/limits.py}). 구간 경계 계산은 {@code StatsService.zoneBounds}. */
public final class Limits {

    private Limits() {}

    /** 장치별 SRSS 한계가 없을 때 쓰는 기본 한계(mm/s RMS). */
    public static final double ZONE_LIMIT_DEFAULT = 4.5;
}
