package com.sensorplatform.stats;

import com.sensorplatform.error.ApiException;
import com.sensorplatform.mapper.StatsMapper;
import com.sensorplatform.security.AppUserPrincipal;
import com.sensorplatform.service.AccessControlService;
import com.sensorplatform.service.SettingStore;
import com.sensorplatform.support.Values;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;

/**
 * 통계 대시보드 조회 (API 명세 1.8). 저장된 measurement / ultra_stat만 읽는다(원본 패킷 재계산 없음).
 * compute-ai가 내려가 있어도 과거 통계 조회는 동작한다(아키텍처 3장).
 */
@Service
public class StatsService {

    public static final String BASELINE_KEY = "ultra_stat_baseline";
    public static final int DEFAULT_BASELINE_DAYS = 7;
    private static final DateTimeFormatter HOUR_KEY = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:00:00");

    // ISO 20816-3 Group 2 기본 구간 비율 (compute-ai limits.py와 동일)
    private static final double ZONE_LIMIT_DEFAULT = 4.5;
    private static final double ZONE_GOOD_RATIO = 1.4 / 4.5;
    private static final double ZONE_CAUTION_RATIO = 2.8 / 4.5;

    public static final List<Map<String, Object>> BANDS = List.of(
        band("band_low_db", "25~35 kHz (저초음파)", "25~35 kHz", 25.0, 35.0),
        band("band_mid_db", "35~50 kHz (핵심 누출)", "35~50 kHz", 35.0, 50.0),
        band("band_high_db", "50~88.8 kHz (고초음파)", "50~88.8 kHz", 50.0, null)
    );

    private final StatsMapper statsMapper;
    private final AccessControlService access;
    private final SettingStore settings;

    /**
     * 통계 서비스를 초기화한다.
     *
     * @param statsMapper 진동·초음파 집계 테이블 MyBatis 매퍼
     * @param access      사용자 그룹별 MAC 접근 제어 서비스
     * @param settings    {@code app_setting} 설정 저장소
     */
    public StatsService(StatsMapper statsMapper, AccessControlService access, SettingStore settings) {
        this.statsMapper = statsMapper;
        this.access = access;
        this.settings = settings;
    }

    /** 초음파 주파수 대역 메타데이터 맵을 생성한다. */
    private static Map<String, Object> band(String key, String label, String shortLabel, Double min, Double max) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("key", key);
        m.put("label", label);
        m.put("short", shortLabel);
        m.put("min_khz", min);
        m.put("max_khz", max);
        return m;
    }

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

    /** 대시보드 대상 장치(이름 있음·표시 ON) + 권한 필터 + 선택 MAC. */
    private List<Map<String, Object>> visibleDevices(AppUserPrincipal user, String mac, boolean ultrasonicOnly) {
        String norm = Values.normalizeMac(mac);
        if (!norm.isEmpty()) {
            access.requireMacAccess(user, norm);
        }
        Set<String> allowed = Set.of();
        if (!user.isAdmin()) {
            allowed = access.allowedMacs(user);
            if (allowed.isEmpty()) return List.of();
        }
        return statsMapper.selectVisibleStatsDevices(norm, ultrasonicOnly, user.isAdmin(), allowed);
    }

    /** device.kind_view: 키 없음 = 보임, true/1 = 보임, false/0/-1 = 숨김. 빈 값이면 null(제한 없음). */
    static Map<String, Boolean> kindView(Object parsed) {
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
    static boolean isShown(Map<String, Boolean> view, String kind) {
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
    public long activeProfileId() {
        Map<String, Object> active = settings.getMap("stat_profile_active");
        long id = active == null ? 0 : Values.toLongOr(active.get("id"), 0);
        if (id > 0 && statsMapper.countStatProfileById(id) > 0) {
            return id;
        }
        Long latest = statsMapper.findLatestStatProfileId();
        return latest == null ? 0 : latest;
    }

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
     * @return 대시보드 응답 맵
     */
    public Map<String, Object> vibrationDashboard(AppUserPrincipal user, String periodKey, String mac, String bucket) {
        Period p = period(periodKey, bucket, LocalDateTime.now());
        long profileId = activeProfileId();
        List<Map<String, Object>> devices = visibleDevices(user, mac, false);

        Map<String, List<String>> kindsByMac = new LinkedHashMap<>();
        if (!devices.isEmpty() && profileId > 0) {
            List<String> macs = devices.stream().map(d -> String.valueOf(d.get("mac"))).toList();
            for (Map<String, Object> row : statsMapper.selectMeasurementKinds(profileId, macs)) {
                kindsByMac.computeIfAbsent(String.valueOf(row.get("mac")), k -> new ArrayList<>())
                    .add(String.valueOf(row.get("sensorType")));
            }
        }

        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> dev : devices) {
            String m = String.valueOf(dev.get("mac"));
            Map<String, Boolean> view = kindView(settings.parseJson(dev.get("kindView")));
            if (view != null && view.values().stream().noneMatch(Boolean::booleanValue)) continue; // 모든 종류 숨김
            List<String> statKinds = kindsByMac.getOrDefault(m, List.of());
            List<String> kinds = statKinds.stream().filter(k -> isShown(view, k)).toList();
            if (kinds.isEmpty()) {
                if (view == null) {
                    if (Values.normalizeMac(Values.str(dev.get("lastSensor"))).startsWith("ULTRA")) continue; // 초음파 전용 센서
                    kinds = List.of("ADXL"); // 통계 전
                } else {
                    List<String> vib = view.entrySet().stream()
                        .filter(e -> e.getValue() && ("ADXL".equals(e.getKey()) || "PIEZO".equals(e.getKey())))
                        .map(Map.Entry::getKey).toList();
                    if (vib.isEmpty()) continue;
                    kinds = vib.subList(0, 1);
                }
            }
            Map<String, Object> zones = loadZones(m);
            for (String kind : kinds) {
                items.add(vibrationItem(dev, kind, profileId, p, zones, statKinds.contains(kind)));
            }
        }

        Map<String, Object> profile = new LinkedHashMap<>();
        profile.put("id", profileId);
        if (profileId > 0) {
            Map<String, Object> row = statsMapper.findStatProfileById(profileId);
            Map<String, Object> s = Values.asMap(settings.parseJson(row.get("settings")));
            profile.put("summary", StatProfileSummary.summary(s));
            profile.put("note", row.get("note"));
            profile.put("createdAt", row.get("created_at"));
        } else {
            profile.put("summary", "통계 기준 없음(compute-ai 첫 집계 전)");
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("updated_at", metaValue("stat_meta"));
        out.put("period", p.key());
        out.put("since", p.start() == null ? "" : p.start().format(HOUR_KEY));
        out.put("bucket", p.bucket());
        out.put("items", items);
        out.put("profile", profile);
        return out;
    }

    /** 장치별 저장된 {@code srss_limit}을 조회해 ISO 구간 경계 맵으로 변환한다. */
    private Map<String, Object> loadZones(String mac) {
        Map<String, Object> r = statsMapper.findSrssLimitByMac(mac);
        if (r == null) return zoneBounds(null, null, null);
        return zoneBounds(Values.toDouble(r.get("limit_mm_s")), Values.toDouble(r.get("good_mm_s")), Values.toDouble(r.get("caution_mm_s")));
    }

    /** 단일 장치·진동 센서 종류의 요약 통계, 최신 SRSS, 시간별/일별 시계열 항목을 구성한다. */
    private Map<String, Object> vibrationItem(
            Map<String, Object> dev, String kind, long profileId, Period p, Map<String, Object> zones, boolean hasStats) {
        String mac = String.valueOf(dev.get("mac"));
        Map<String, Object> item = new LinkedHashMap<>(
            statsMapper.selectVibrationSummary(mac, kind, profileId, p.start()));
        item.put("mac", mac);
        item.put("display_name", dev.get("displayName"));
        item.put("location", dev.get("location"));
        item.put("sensor_type", kind);
        item.put("limit", zones.get("limit"));
        item.put("zones", zones);
        item.put("has_stats", hasStats);

        Map<String, Object> latest = statsMapper.findLatestVibrationMeasurement(mac, kind, profileId);
        item.put("latest_srss_mms", latest == null ? null : latest.get("srss_mms"));
        item.put("latest_at", latest == null ? null : latest.get("last_at"));

        List<Map<String, Object>> series = "hour".equals(p.bucket())
            ? statsMapper.selectVibrationSeriesHourly(mac, kind, profileId, p.start())
            : statsMapper.selectVibrationSeriesDaily(mac, kind, profileId, p.start());
        item.put("series", series);
        return item;
    }

    // ---------------- 초음파 대시보드 ----------------
    /** {@code app_setting.ultra_stat_baseline}에서 초음파 기준 기간 설정을 읽어 정규화해 반환한다. */
    public Map<String, Object> baselineSetting() {
        return cleanBaseline(settings.getMap(BASELINE_KEY));
    }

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
    public Map<String, Object> updateBaseline(AppUserPrincipal user, Map<String, Object> body) {
        access.requireOperatorOrAdmin(user);
        Map<String, Object> setting = baselineSetting();
        Map<String, Object> starts = (Map<String, Object>) setting.get("starts");
        boolean changed = false;
        if (body.containsKey("days")) {
            access.requireAdmin(user);
            setting.put("days", Values.intInRange(body.get("days"), "days", DEFAULT_BASELINE_DAYS, 1, 90));
            changed = true;
        }
        String mac = Values.normalizeMac(Values.str(body.get("mac")));
        String action = Values.str(body.get("action"));
        if (!mac.isEmpty() || !action.isEmpty()) {
            if (mac.isEmpty() || !("reset".equals(action) || "auto".equals(action))) {
                throw ApiException.badRequest("mac과 action(reset | auto)을 함께 보내야 합니다.");
            }
            access.requireMacAccess(user, mac);
            if ("reset".equals(action)) starts.put(mac, LocalDateTime.now().truncatedTo(ChronoUnit.HOURS).format(HOUR_KEY));
            else starts.remove(mac);
            changed = true;
        }
        if (!changed) throw ApiException.badRequest("days 또는 mac·action이 필요합니다.");
        Map<String, Object> clean = cleanBaseline(setting);
        settings.put(BASELINE_KEY, clean);
        return clean;
    }

    /** 특정 MAC의 기준 기간([start, start+days)) 내 {@code ultra_stat} 행들을 Leq 합산해 기준 피크·바닥 dB를 계산한다. */
    private Map<String, Object> baselineFor(String mac, Map<String, Object> setting, LocalDateTime firstHour, LocalDateTime now) {
        Map<String, Object> starts = Values.asMap(setting.get("starts"));
        LocalDateTime start = starts != null && starts.get(mac) != null ? Values.toLdt(starts.get(mac)) : firstHour;
        if (start == null) return null;
        int days = ((Number) setting.get("days")).intValue();
        LocalDateTime end = start.plusDays(days);
        List<Map<String, Object>> rows = statsMapper.selectUltraStatsBetween(mac, start, end);
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("start", start.format(HOUR_KEY));
        info.put("end", end.format(HOUR_KEY));
        info.put("days", days);
        info.put("manual", starts != null && starts.containsKey(mac));
        info.put("collecting", now.isBefore(end));
        info.put("hour_count", rows.size());
        if (rows.isEmpty()) {
            info.put("packet_count", 0);
            info.put("peak_db", null);
            info.put("floor_db", null);
            return info;
        }
        UltraStatMath.Row merged = UltraStatMath.mergeAll(toRows(rows));
        info.put("packet_count", merged.packetCount);
        info.put("peak_db", UltraStatMath.round(merged.leq.get("peak_db"), 2));
        info.put("floor_db", UltraStatMath.round(merged.leq.get("floor_db"), 2));
        return info;
    }

    /** DB 조회 결과 맵 목록을 {@link UltraStatMath.Row} 도메인 행 목록으로 변환한다. */
    private List<UltraStatMath.Row> toRows(List<Map<String, Object>> rows) {
        List<UltraStatMath.Row> out = new ArrayList<>(rows.size());
        for (Map<String, Object> r : rows) out.add(UltraStatMath.Row.fromDb(r, settings.parseJson(r.get("peak_hist"))));
        return out;
    }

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
     * @return 초음파 대시보드 응답 맵
     */
    public Map<String, Object> ultrasonicDashboard(AppUserPrincipal user, String periodKey, String mac, String bucket) {
        LocalDateTime now = LocalDateTime.now();
        Period p = period(periodKey, bucket, now);
        Map<String, Object> baseline = baselineSetting();
        List<Map<String, Object>> devices = visibleDevices(user, mac, true);

        List<Map<String, Object>> sensors = new ArrayList<>();
        long totalPackets = 0;
        int withData = 0;
        for (Map<String, Object> dev : devices) {
            String m = String.valueOf(dev.get("mac"));
            Map<String, Boolean> view = kindView(settings.parseJson(dev.get("kindView")));
            if (!isShown(view, "ULTRASONIC")) continue;

            List<UltraStatMath.Row> rows = toRows(statsMapper.selectUltraStatsSince(m, p.start()));
            LocalDateTime first = statsMapper.findFirstUltraStatHour(m);
            Map<String, Object> base = baselineFor(m, baseline, first, now);
            Object basePeak = base == null ? null : base.get("peak_db");
            Object baseFloor = base == null ? null : base.get("floor_db");

            Map<String, Object> summary = null;
            if (!rows.isEmpty()) {
                UltraStatMath.Row merged = UltraStatMath.mergeAll(rows);
                LocalDateTime peakHour = rows.get(0).hour;
                double peakMax = rows.get(0).peakDbMax == null ? Double.NEGATIVE_INFINITY : rows.get(0).peakDbMax;
                for (UltraStatMath.Row r : rows) {
                    if (r.peakDbMax != null && r.peakDbMax >= peakMax) {
                        peakMax = r.peakDbMax;
                        peakHour = r.hour;
                    }
                }
                summary = UltraStatMath.view(merged);
                summary.put("hour_count", rows.size());
                summary.put("peak_hour", peakHour == null ? null : peakHour.format(HOUR_KEY));
                summary.put("delta_peak_db", UltraStatMath.delta(summary.get("peak_db"), basePeak));
                summary.put("delta_floor_db", UltraStatMath.delta(summary.get("floor_db"), baseFloor));
                summary.put("first_at", merged.firstAt);
                summary.put("last_at", merged.lastAt);
                totalPackets += merged.packetCount;
                withData++;
            }

            Map<String, Object> latestRow = statsMapper.findLatestUltraStat(m);
            Map<String, Object> latest = null;
            if (latestRow != null) {
                UltraStatMath.Row lr = toRows(List.of(latestRow)).get(0);
                latest = new LinkedHashMap<>();
                latest.put("hour", lr.hour == null ? null : lr.hour.format(HOUR_KEY));
                latest.putAll(UltraStatMath.view(lr));
                latest.put("delta_peak_db", UltraStatMath.delta(latest.get("peak_db"), basePeak));
                latest.put("delta_floor_db", UltraStatMath.delta(latest.get("floor_db"), baseFloor));
            }

            Map<String, Object> s = new LinkedHashMap<>();
            s.put("mac", m);
            s.put("name", dev.get("displayName"));
            s.put("location", dev.get("location") == null ? "" : dev.get("location"));
            s.put("last_at", dev.get("lastAt"));
            s.put("baseline", base);
            s.put("latest", latest);
            s.put("summary", summary);
            s.put("series", rollup(rows, p.bucket(), basePeak, baseFloor));
            sensors.add(s);
        }

        // 기준 대비 피크 변화(ΔdB) 큰 순 → 피크 Leq 큰 순, 통계 없는 센서는 아래로
        sensors.sort(Comparator
            .comparing((Map<String, Object> s) -> s.get("summary") == null ? 1 : 0)
            .thenComparing(s -> -numOr(Values.asMap(s.get("summary")), "delta_peak_db", -9999.0))
            .thenComparing(s -> -numOr(Values.asMap(s.get("summary")), "peak_db", -9999.0))
            .thenComparing(s -> String.valueOf(s.get("name"))));

        Map<String, Object> totals = new LinkedHashMap<>();
        totals.put("sensors", sensors.size());
        totals.put("with_data", withData);
        totals.put("packets", totalPackets);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("period", p.key());
        out.put("bucket", p.bucket());
        out.put("start", p.start() == null ? "" : p.start().format(HOUR_KEY));
        out.put("updated_at", metaValue("ultra_stat_meta"));
        out.put("baseline_days", baseline.get("days"));
        out.put("bands", BANDS);
        out.put("totals", totals);
        out.put("sensors", sensors);
        return out;
    }

    /** 정렬 Comparator용 보조 함수: 맵에서 숫자 값을 읽고 없으면 기본값을 반환한다. */
    private static double numOr(Map<String, Object> m, String key, double def) {
        if (m == null) return def;
        Double d = Values.toDouble(m.get(key));
        return d == null ? def : d;
    }

    /** 시간 단위 {@code ultra_stat} 행 목록을 지정된 버킷({@code hour|day})으로 에너지 가중 롤업한다. */
    private static List<Map<String, Object>> rollup(List<UltraStatMath.Row> rows, String bucket, Object basePeak, Object baseFloor) {
        Map<String, UltraStatMath.Row> grouped = new LinkedHashMap<>();
        Map<String, String> labels = new LinkedHashMap<>();
        for (UltraStatMath.Row r : rows) {
            if (r.hour == null) continue;
            String key;
            String label;
            if ("day".equals(bucket)) {
                key = r.hour.toLocalDate().toString();
                label = key.substring(5);
            } else {
                key = r.hour.format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH"));
                label = r.hour.format(DateTimeFormatter.ofPattern("MM-dd HH")) + "시";
            }
            labels.putIfAbsent(key, label);
            grouped.put(key, UltraStatMath.merge(grouped.get(key), r));
        }
        List<Map<String, Object>> series = new ArrayList<>();
        for (Map.Entry<String, UltraStatMath.Row> e : grouped.entrySet()) {
            Map<String, Object> v = new LinkedHashMap<>();
            v.put("bucket", e.getKey());
            v.put("label", labels.get(e.getKey()));
            v.putAll(UltraStatMath.view(e.getValue()));
            v.put("delta_peak_db", UltraStatMath.delta(v.get("peak_db"), basePeak));
            v.put("delta_floor_db", UltraStatMath.delta(v.get("floor_db"), baseFloor));
            v.put("last_at", e.getValue().lastAt);
            series.add(v);
        }
        return series;
    }

    // ---------------- 메타 · 프로파일 ----------------
    /** 통계 메타 테이블({@code stat_meta} 또는 {@code ultra_stat_meta})의 마지막 집계 시각({@code updated_at})을 조회한다. */
    public String metaValue(String table) {
        String val;
        if ("stat_meta".equals(table)) {
            val = statsMapper.findStatMetaUpdatedAt();
        } else if ("ultra_stat_meta".equals(table)) {
            val = statsMapper.findUltraStatMetaUpdatedAt();
        } else {
            return "";
        }
        return val == null ? "" : val;
    }

    /** 저장된 진동 통계 기준({@code stat_profile}) 목록과 현재 활성·최신 프로파일 ID를 반환한다. */
    public Map<String, Object> profiles() {
        long active = activeProfileId();
        List<Map<String, Object>> rows = statsMapper.selectStatProfiles();
        for (Map<String, Object> r : rows) {
            Object s = settings.parseJson(r.get("settings"));
            r.put("settings", s);
            r.put("summary", StatProfileSummary.summary(Values.asMap(s)));
            r.put("active", Values.toLongOr(r.get("id"), -1) == active);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("active", active);
        out.put("latest", rows.isEmpty() ? 0 : rows.get(0).get("id"));
        out.put("items", rows);
        return out;
    }
}
