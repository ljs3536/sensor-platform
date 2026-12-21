package com.sensorplatform.stats.service.impl;

import com.sensorplatform.analysis.service.DspService;
import com.sensorplatform.common.dto.ItemsResponse;
import com.sensorplatform.common.error.ApiException;
import com.sensorplatform.common.security.AppUserPrincipal;
import com.sensorplatform.common.support.Values;
import com.sensorplatform.stats.dto.StatBaselineRequest;
import com.sensorplatform.stats.dto.StatProfileRequest;
import com.sensorplatform.stats.dto.StatsRebuildRequest;
import com.sensorplatform.stats.dto.StatsStatusResponse;
import com.sensorplatform.stats.dto.UltrasonicStatsResponse;
import com.sensorplatform.stats.dto.VibrationStatsResponse;
import com.sensorplatform.stats.job.StatsJob;
import com.sensorplatform.stats.mapper.StatsMapper;
import com.sensorplatform.stats.service.StatsService;
import com.sensorplatform.stats.support.StatProfileSummary;
import com.sensorplatform.stats.support.UltraStatMath;
import com.sensorplatform.stats.vo.SrssLimitVO;
import com.sensorplatform.stats.vo.StatDeviceVO;
import com.sensorplatform.stats.vo.StatProfileVO;
import com.sensorplatform.system.service.AuditService;
import com.sensorplatform.system.service.SettingStore;
import com.sensorplatform.user.service.AccessControlService;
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
import org.springframework.transaction.support.TransactionTemplate;

/** {@link StatsService} 구현. */
@Service("statsService")
public class StatsServiceImpl implements StatsService {

    private static final Set<String> REBUILD_TARGETS = Set.of("vibration", "ultrasonic", "all");

    private static final List<Map<String, Object>> BANDS = List.of(
        band("band_low_db", "25~35 kHz (저초음파)", "25~35 kHz", 25.0, 35.0),
        band("band_mid_db", "35~50 kHz (핵심 누출)", "35~50 kHz", 35.0, 50.0),
        band("band_high_db", "50~88.8 kHz (고초음파)", "50~88.8 kHz", 50.0, null)
    );

    private final StatsMapper statsMapper;
    private final AccessControlService access;
    private final SettingStore settings;
    private final DspService dsp;
    private final StatsJob statsJob;
    private final AuditService audit;
    private final TransactionTemplate tx;

    public StatsServiceImpl(StatsMapper statsMapper, AccessControlService access, SettingStore settings, DspService dsp,
                        StatsJob statsJob, AuditService audit, TransactionTemplate tx) {
        this.statsMapper = statsMapper;
        this.access = access;
        this.settings = settings;
        this.dsp = dsp;
        this.statsJob = statsJob;
        this.audit = audit;
        this.tx = tx;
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

    /** 대시보드 대상 장치(이름 있음·표시 ON) + 권한 필터 + 선택 MAC. */
    private List<StatDeviceVO> visibleDevices(AppUserPrincipal user, String mac, boolean ultrasonicOnly) {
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

    // ---------------- 진동 대시보드 ----------------
    /**
     * 현재 활성화된 진동 통계 프로파일 ID를 반환한다.
     * <p>
     * {@code app_setting.stat_profile_active}에 유효한 ID가 있으면 사용하고, 없으면 최신 {@code stat_profile.id}로 폴백한다.
     *
     * @return 활성 프로파일 ID(프로파일이 없으면 0)
     */
    @Override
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
    @Override
    public VibrationStatsResponse vibrationDashboard(AppUserPrincipal user, String periodKey, String mac, String bucket) {
        Period p = StatsService.period(periodKey, bucket, LocalDateTime.now());
        long profileId = activeProfileId();
        List<StatDeviceVO> devices = visibleDevices(user, mac, false);

        Map<String, List<String>> kindsByMac = new LinkedHashMap<>();
        if (!devices.isEmpty() && profileId > 0) {
            List<String> macs = devices.stream().map(StatDeviceVO::getMac).toList();
            for (Map<String, Object> row : statsMapper.selectMeasurementKinds(profileId, macs)) {
                kindsByMac.computeIfAbsent(String.valueOf(row.get("mac")), k -> new ArrayList<>())
                    .add(String.valueOf(row.get("sensorType")));
            }
        }

        List<Map<String, Object>> items = new ArrayList<>();
        for (StatDeviceVO dev : devices) {
            String m = dev.getMac();
            Map<String, Boolean> view = StatsService.kindView(settings.parseJson(dev.getKindView()));
            if (view != null && view.values().stream().noneMatch(Boolean::booleanValue)) continue; // 모든 종류 숨김
            List<String> statKinds = kindsByMac.getOrDefault(m, List.of());
            List<String> kinds = statKinds.stream().filter(k -> StatsService.isShown(view, k)).toList();
            if (kinds.isEmpty()) {
                if (view == null) {
                    if (Values.normalizeMac(Values.str(dev.getLastSensor())).startsWith("ULTRA")) continue; // 초음파 전용 센서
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
            StatProfileVO row = statsMapper.findStatProfileById(profileId);
            Map<String, Object> s = Values.asMap(settings.parseJson(row.getSettingsJson()));
            profile.put("summary", StatProfileSummary.summary(s));
            profile.put("note", row.getNote());
            profile.put("createdAt", row.getCreatedAt());
        } else {
            profile.put("summary", "통계 기준 없음(첫 집계 전)");
        }

        VibrationStatsResponse out = new VibrationStatsResponse();
        out.setUpdatedAt(metaValue("stat_meta"));
        out.setPeriod(p.key());
        out.setSince(p.start() == null ? "" : p.start().format(HOUR_KEY));
        out.setBucket(p.bucket());
        out.setItems(items);
        out.setProfile(profile);
        return out;
    }

    /** 장치별 저장된 {@code srss_limit}을 조회해 ISO 구간 경계 맵으로 변환한다. */
    private Map<String, Object> loadZones(String mac) {
        SrssLimitVO r = statsMapper.findSrssLimitByMac(mac);
        if (r == null) return StatsService.zoneBounds(null, null, null);
        return StatsService.zoneBounds(r.getLimitMmS(), r.getGoodMmS(), r.getCautionMmS());
    }

    /** 단일 장치·진동 센서 종류의 요약 통계, 최신 SRSS, 시간별/일별 시계열 항목을 구성한다. */
    private Map<String, Object> vibrationItem(
            StatDeviceVO dev, String kind, long profileId, Period p, Map<String, Object> zones, boolean hasStats) {
        String mac = dev.getMac();
        Map<String, Object> item = new LinkedHashMap<>(
            statsMapper.selectVibrationSummary(mac, kind, profileId, p.start()));
        item.put("mac", mac);
        item.put("display_name", dev.getDisplayName());
        item.put("location", dev.getLocation());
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
    private Map<String, Object> loadBaseline() {
        return StatsService.cleanBaseline(settings.getMap(BASELINE_KEY));
    }

    /** 초음파 기준 기간 설정({@code days}, MAC별 {@code starts}). 비관리자에게는 허용 MAC의 시작 시각만 준다. */
    @Override
    public Map<String, Object> baselineSetting(AppUserPrincipal user) {
        Map<String, Object> b = loadBaseline();
        if (!user.isAdmin()) {
            // 다른 현장 센서의 기준 시작 시각은 보여주지 않는다
            Set<String> allowed = access.allowedMacs(user);
            Map<String, Object> starts = Values.asMap(b.get("starts"));
            if (starts != null) starts.keySet().retainAll(allowed);
        }
        return b;
    }

    /**
     * 기준 기간 변경. ADMIN: {days} 및 {mac, action}. OPERATOR: 할당 MAC의 {mac, action}만.
     * action=reset → 지금 시각부터 기준을 다시 모음, auto → 첫 집계 시각부터(자동)로 되돌림.
     */
    @SuppressWarnings("unchecked")
    @Override
    public Map<String, Object> updateBaseline(AppUserPrincipal user, StatBaselineRequest body, String ip) {
        access.requireOperatorOrAdmin(user);
        Map<String, Object> setting = loadBaseline();
        Map<String, Object> starts = (Map<String, Object>) setting.get("starts");
        boolean changed = false;
        if (body.has("days")) {
            access.requireAdmin(user);
            setting.put("days", Values.intInRange(body.getDays(), "days", DEFAULT_BASELINE_DAYS, 1, 90));
            changed = true;
        }
        String mac = Values.normalizeMac(Values.str(body.getMac()));
        String action = Values.str(body.getAction());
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
        settings.put(BASELINE_KEY, StatsService.cleanBaseline(setting));
        Map<String, Object> detail = new LinkedHashMap<>();
        if (body.has("days")) detail.put("days", body.getDays());
        if (body.getMac() != null) detail.put("mac", body.getMac());
        if (body.getAction() != null) detail.put("action", body.getAction());
        audit.record(user.getId(), user.getUsername(), "ULTRA_BASELINE_UPDATE", mac, detail, ip);
        return baselineSetting(user);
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
     * @return 초음파 대시보드 응답
     */
    @Override
    public UltrasonicStatsResponse ultrasonicDashboard(AppUserPrincipal user, String periodKey, String mac, String bucket) {
        LocalDateTime now = LocalDateTime.now();
        Period p = StatsService.period(periodKey, bucket, now);
        Map<String, Object> baseline = loadBaseline();
        List<StatDeviceVO> devices = visibleDevices(user, mac, true);

        List<Map<String, Object>> sensors = new ArrayList<>();
        long totalPackets = 0;
        int withData = 0;
        for (StatDeviceVO dev : devices) {
            String m = dev.getMac();
            Map<String, Boolean> view = StatsService.kindView(settings.parseJson(dev.getKindView()));
            if (!StatsService.isShown(view, "ULTRASONIC")) continue;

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
            s.put("name", dev.getDisplayName());
            s.put("location", dev.getLocation() == null ? "" : dev.getLocation());
            s.put("last_at", dev.getLastAt());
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

        UltrasonicStatsResponse out = new UltrasonicStatsResponse();
        out.setPeriod(p.key());
        out.setBucket(p.bucket());
        out.setStart(p.start() == null ? "" : p.start().format(HOUR_KEY));
        out.setUpdatedAt(metaValue("ultra_stat_meta"));
        out.setBaselineDays(baseline.get("days"));
        out.setBands(BANDS);
        out.setTotals(totals);
        out.setSensors(sensors);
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
    @Override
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

    /** 저장된 진동 통계 기준({@code stat_profile}) 목록에 현재 활성({@code active})·최신({@code latest}) 번호를 덧붙여 반환한다. */
    @Override
    public ItemsResponse<StatProfileVO> profiles() {
        long active = activeProfileId();
        List<StatProfileVO> rows = statsMapper.selectStatProfiles();
        for (StatProfileVO r : rows) {
            Object s = settings.parseJson(r.getSettingsJson());
            r.setSettings(s);
            r.setSummary(StatProfileSummary.summary(Values.asMap(s)));
            r.setActive(r.getId() == active);
        }
        return ItemsResponse.of(rows).with("active", active).with("latest", rows.isEmpty() ? 0L : rows.get(0).getId());
    }

    /**
     * 새 진동 통계 기준 저장 + 즉시 활성화 + 진동 전체 재집계(ADMIN 전용).
     * 검증은 {@link DspService}가 수행하며, 재집계 중이면 409(기준이 섞이지 않도록 저장 전에 거절).
     */
    @Override
    public ItemsResponse<StatProfileVO> createProfile(AppUserPrincipal user, StatProfileRequest body, String ip) {
        access.requireAdmin(user);
        if (Boolean.TRUE.equals(statsJob.status().get("rebuilding"))) {
            throw ApiException.conflict("STATS_REBUILDING", "통계를 다시 계산하는 중입니다. 끝난 뒤 저장하세요.");
        }
        String note = Values.str(body.getNote());
        if (note.length() > 200) throw ApiException.badRequest("메모는 200자 이하여야 합니다.");
        Map<String, Object> checked = dsp.validate("stat_profile", body.getSettings());

        StatProfileVO profile = new StatProfileVO();
        profile.setSettingsJson(settings.toJson(checked.get("value")));
        profile.setNote(note);
        tx.executeWithoutResult(status -> {
            statsMapper.insertStatProfile(profile);
            settings.put("stat_profile_active", Map.of("id", profile.getId()));
        });

        boolean rebuildStarted = statsJob.triggerRebuildAsync("vibration");
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("profileId", profile.getId());
        detail.put("summary", checked.get("summary"));
        detail.put("rebuildStarted", rebuildStarted);
        audit.record(user.getId(), user.getUsername(), "STAT_PROFILE_CREATE", "", detail, ip);
        return profiles().with("createdId", profile.getId()).with("rebuildStarted", rebuildStarted);
    }

    /** 통계 최종 갱신 시각·활성 기준·재집계 진행 상태({@link StatsJob}) */
    @Override
    public StatsStatusResponse status() {
        Map<String, Object> job = statsJob.status();
        StatsStatusResponse out = new StatsStatusResponse();
        out.setVibrationUpdatedAt(metaValue("stat_meta"));
        out.setUltrasonicUpdatedAt(metaValue("ultra_stat_meta"));
        out.setActiveProfileId(activeProfileId());
        out.setRebuilding(Boolean.TRUE.equals(job.get("rebuilding")));
        out.setRebuildTarget(job.getOrDefault("rebuild_target", ""));
        out.setComputeAvailable(true);
        out.setRecomputePending(job.getOrDefault("recompute_pending", 0L));
        return out;
    }

    /** 통계 비동기 재집계를 시작한다(ADMIN 전용, 진행 중이면 409). 시작한 대상을 돌려준다. */
    @Override
    public String rebuild(AppUserPrincipal user, StatsRebuildRequest body, String ip) {
        access.requireAdmin(user);
        String target = body == null ? "all" : Values.str(body.getTarget()).toLowerCase();
        if (!REBUILD_TARGETS.contains(target)) {
            throw ApiException.badRequest("target은 vibration, ultrasonic, all 중 하나여야 합니다.");
        }
        if (!statsJob.triggerRebuildAsync(target)) {
            throw ApiException.conflict("STATS_REBUILDING", "통계 재집계가 이미 진행 중입니다.");
        }
        audit.record(user.getId(), user.getUsername(), "STATS_REBUILD", "", Map.of("target", target), ip);
        return target;
    }
}
