package com.sensorplatform.stats.service;

import com.sensorplatform.analysis.service.DspService;
import com.sensorplatform.common.dto.ItemsResponse;
import com.sensorplatform.common.security.AppUserPrincipal;
import com.sensorplatform.common.support.Values;
import com.sensorplatform.stats.dto.StatBaselineRequest;
import com.sensorplatform.stats.dto.StatProfileRequest;
import com.sensorplatform.stats.dto.StatsRebuildRequest;
import com.sensorplatform.stats.dto.StatsStatusResponse;
import com.sensorplatform.stats.dto.UltrasonicStatsResponse;
import com.sensorplatform.stats.dto.VibrationStatsResponse;
import com.sensorplatform.stats.job.StatsJob;
import com.sensorplatform.stats.vo.StatProfileVO;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 통계 대시보드 조회 (API 명세 1.8). 저장된 measurement / ultra_stat만 읽는다(원본 패킷 재계산 없음).
 * {@code sensor-ai}가 내려가 있어도 통계 조회와 재집계는 Spring 내부에서 정상 동작한다(아키텍처 3장).
 */
public interface StatsService {


    public static final String BASELINE_KEY = "ultra_stat_baseline";

    public static final int DEFAULT_BASELINE_DAYS = 7;

    /** 시(hour) 단위 시각 표기 */
    public static final DateTimeFormatter HOUR_KEY = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:00:00");


    // ISO 20816-3 Group 2 기본 구간 비율
    public static final double ZONE_LIMIT_DEFAULT = 4.5;

    public static final double ZONE_GOOD_RATIO = 1.4 / 4.5;

    public static final double ZONE_CAUTION_RATIO = 2.8 / 4.5;


    // ---------------- 공통 ----------------
    /** 정규화된 조회 기간(키·시작 시각·집계 버킷 단위) 레코드. */
    public record Period(String key, LocalDateTime start, String bucket) {}


    /**
     * 요청된 기간 문자열({@code 24h|7d|30d|all})과 버킷({@code hour|day})을 시작 시각과 함께 정규화한다.
     *
     * @param period 기간 키
     * @param bucket 버킷 단위(생략 시 24h는 hour, 그 외는 day)
     * @param now    기준 현재 시각
     * @return 정규화된 {@link Period}
     */
    public static Period period(String period, String bucket, LocalDateTime now) {
        String p = switch (period == null ? "" : period) {
            case "24h", "7d", "30d", "all" -> period;
            default -> "24h";
        };
        LocalDateTime start = switch (p) {
            case "24h" -> now.truncatedTo(ChronoUnit.HOURS).minusHours(23);
            case "7d" -> now.truncatedTo(ChronoUnit.DAYS).minusDays(6);
            case "30d" -> now.truncatedTo(ChronoUnit.DAYS).minusDays(29);
            default -> null;
        };
        String b = "hour".equals(bucket) || "day".equals(bucket) ? bucket : ("24h".equals(p) ? "hour" : "day");
        return new Period(p, start, b);
    }


    /** device.kind_view: 키 없음 = 보임, true/1 = 보임, false/0/-1 = 숨김. 빈 값이면 null(제한 없음). */
    public static Map<String, Boolean> kindView(Object parsed) {
        Map<String, Object> m = Values.asMap(parsed);
        if (m == null || m.isEmpty()) return null;
        Map<String, Boolean> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : m.entrySet()) {
            String k = Values.normalizeMac(e.getKey());
            String kind = k.startsWith("ADXL") || k.equals("MEMS") ? "ADXL" : k.startsWith("PIEZO") ? "PIEZO"
                : k.startsWith("ULTRA") ? "ULTRASONIC" : "";
            if (kind.isEmpty()) continue;
            Object v = e.getValue();
            boolean shown = v instanceof Boolean b ? b : Values.toLongOr(v, 1) == 1;
            out.put(kind, shown);
        }
        return out.isEmpty() ? null : out;
    }


    /** {@code kind_view} 맵에서 특정 센서 종류가 표시 대상인지 확인한다. */
    public static boolean isShown(Map<String, Boolean> view, String kind) {
        return view == null || view.getOrDefault(kind, true);
    }


    // ---------------- 진동 대시보드 ----------------
    /**
     * 현재 활성화된 진동 통계 프로파일 ID를 반환한다.
     * <p>
     * {@code app_setting.stat_profile_active}에 유효한 ID가 있으면 사용하고, 없으면 최신 {@code stat_profile.id}로 폴백한다.
     *
     * @return 활성 프로파일 ID(프로파일이 없으면 0)
     */
    long activeProfileId();


    /**
     * 진동 SRSS 임계값(양호/주의/위험 경계)을 계산한다.
     * <p>
     * 사용자 지정 {@code 0 < good < caution < limit}가 유효하면 그대로 사용하고,
     * 아니면 ISO 20816-3 Group 2 기본 비율(1.4/4.5, 2.8/4.5)을 적용한다.
     *
     * @param limit   위험 상한(mm/s)
     * @param good    양호 상한(mm/s, 선택)
     * @param caution 주의 상한(mm/s, 선택)
     * @return {@code good}, {@code caution}, {@code limit}, {@code custom}을 포함한 맵
     */
    public static Map<String, Object> zoneBounds(Double limit, Double good, Double caution) {
        double lim = limit != null && limit > 0 ? limit : ZONE_LIMIT_DEFAULT;
        boolean custom = good != null && caution != null && 0 < good && good < caution && caution < lim;
        double g = custom ? good : lim * ZONE_GOOD_RATIO;
        double c = custom ? caution : lim * ZONE_CAUTION_RATIO;
        Map<String, Object> z = new LinkedHashMap<>();
        z.put("good", g);
        z.put("caution", c);
        z.put("limit", lim);
        z.put("custom", custom);
        return z;
    }


    /**
     * 진동 통계 대시보드 응답 데이터를 조합한다.
     * <p>
     * 권한 필터링된 장치별로 {@code kind_view} 표시 설정과 실제 {@code measurement} 집계 종류(ADXL/PIEZO)를 교차 판단하여
     * 장치×센서종류 단위 요약·최신값·시계열 버킷과 활성 프로파일 메타데이터를 반환한다.
     *
     * @param user      인증 사용자(그룹 스코프 적용)
     * @param periodKey 조회 기간({@code 24h|7d|30d|all})
     * @param mac       특정 MAC 필터(선택)
     * @param bucket    시계열 버킷({@code hour|day}, 선택)
     * @return 대시보드 응답
     */
    VibrationStatsResponse vibrationDashboard(AppUserPrincipal user, String periodKey, String mac, String bucket);


    /** 초음파 기준 기간 설정({@code days}, MAC별 {@code starts}). 비관리자에게는 허용 MAC의 시작 시각만 준다. */
    Map<String, Object> baselineSetting(AppUserPrincipal user);


    /** 초음파 기준 기간 설정({@code days}: 1~90일, {@code starts}: MAC별 정시 시작 시각)을 정제한다. */
    public static Map<String, Object> cleanBaseline(Map<String, Object> raw) {
        Map<String, Object> v = raw == null ? Map.of() : raw;
        long days = Values.toLongOr(v.get("days"), DEFAULT_BASELINE_DAYS);
        days = Math.max(1, Math.min(90, days));
        Map<String, Object> starts = new LinkedHashMap<>();
        Map<String, Object> rawStarts = Values.asMap(v.get("starts"));
        if (rawStarts != null) {
            for (Map.Entry<String, Object> e : rawStarts.entrySet()) {
                LocalDateTime t = Values.toLdt(e.getValue());
                String mac = Values.normalizeMac(e.getKey());
                if (!mac.isEmpty() && t != null) starts.put(mac, t.truncatedTo(ChronoUnit.HOURS).format(HOUR_KEY));
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("days", (int) days);
        out.put("starts", starts);
        return out;
    }


    /**
     * 기준 기간 변경. ADMIN: {days} 및 {mac, action}. OPERATOR: 할당 MAC의 {mac, action}만.
     * action=reset → 지금 시각부터 기준을 다시 모음, auto → 첫 집계 시각부터(자동)로 되돌림.
     */
    @SuppressWarnings("unchecked")
    Map<String, Object> updateBaseline(AppUserPrincipal user, StatBaselineRequest body, String ip);


    /**
     * 초음파 통계 대시보드 응답 데이터를 조합한다.
     * <p>
     * 권한 필터링된 초음파 장치별로 기준 기간(baseline) 대비 ΔdB, 기간 합산 Leq·L10·L90,
     * 최신 시간 통계, 시간별/일별 롤업 시계열을 계산하고 변화량(Δ피크 dB)이 큰 순으로 정렬한다.
     *
     * @param user      인증 사용자(그룹 스코프 적용)
     * @param periodKey 조회 기간({@code 24h|7d|30d|all})
     * @param mac       특정 MAC 필터(선택)
     * @param bucket    시계열 버킷({@code hour|day}, 선택)
     * @return 초음파 대시보드 응답
     */
    UltrasonicStatsResponse ultrasonicDashboard(AppUserPrincipal user, String periodKey, String mac, String bucket);


    // ---------------- 메타 · 프로파일 ----------------
    /** 통계 메타 테이블({@code stat_meta} 또는 {@code ultra_stat_meta})의 마지막 집계 시각({@code updated_at})을 조회한다. */
    String metaValue(String table);


    /** 저장된 진동 통계 기준({@code stat_profile}) 목록에 현재 활성({@code active})·최신({@code latest}) 번호를 덧붙여 반환한다. */
    ItemsResponse<StatProfileVO> profiles();


    /**
     * 새 진동 통계 기준 저장 + 즉시 활성화 + 진동 전체 재집계(ADMIN 전용).
     * 검증은 {@link DspService}가 수행하며, 재집계 중이면 409(기준이 섞이지 않도록 저장 전에 거절).
     */
    ItemsResponse<StatProfileVO> createProfile(AppUserPrincipal user, StatProfileRequest body, String ip);


    /** 통계 최종 갱신 시각·활성 기준·재집계 진행 상태({@link StatsJob}) */
    StatsStatusResponse status();


    /** 통계 비동기 재집계를 시작한다(ADMIN 전용, 진행 중이면 409). 시작한 대상을 돌려준다. */
    String rebuild(AppUserPrincipal user, StatsRebuildRequest body, String ip);
}
