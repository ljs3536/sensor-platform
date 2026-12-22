package com.sensorplatform.stats.job;

import com.sensorplatform.common.job.JobLock;
import com.sensorplatform.common.job.WorkerHeartbeat;
import com.sensorplatform.dsp.DspSettings;
import com.sensorplatform.dsp.HourlyStats;
import com.sensorplatform.dsp.PyTime;
import com.sensorplatform.dsp.UltrasonicDb;
import com.sensorplatform.dsp.VibrationEngine;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Phase D3 매시간 진동·초음파 통계 집계 및 비동기 전체 재집계 작업(Python {@code stats_worker.py} 이식).
 * <p>
 * - 커서({@code worker_cursor}) + {@code inserted_at} 안정구간 이후 영향받은 {@code (mac, hour)} 버킷의 전체 패킷을
 *   처음부터 재계산해 {@code measurement}·{@code ultra_stat}에 UPSERT한다.
 * - {@code stats_compute}·{@code stats_rebuild} MariaDB 이름 잠금으로 프로세스 내·프로세스 간 경합을 직렬화한다.
 * - Phase F: 버킷 계산은 통계 제외 규칙({@code stat_exclusion})에 걸린 패킷을 빼고 하며, 남는 패킷이 없으면 그 시간 행을 지운다.
 *   규칙 등록·삭제로 쌓인 부분 재집계 대기열({@code stat_recompute})은 {@link #drainRecompute()}가 같은 잠금 안에서 처리한다.
 */
public class StatsJob {

    private static final Logger log = LoggerFactory.getLogger(StatsJob.class);

    public static final String LOCK_COMPUTE = "stats_compute";
    public static final String LOCK_REBUILD = "stats_rebuild";
    static final int COMPUTE_LOCK_WAIT_S = 600;
    public static final String LOCK_ENGINE_SWITCH = "stats_engine_switch";
    public static final String ENGINE_SWITCH_NOTE = "Java 엔진 전환";
    private static final int FETCH_BATCH = 500;
    static final int RECOMPUTE_BATCH = 200;

    private final StatsStore store;
    private final WorkerHeartbeat heartbeat;
    private final WorkerHeartbeat rebuildBeat;
    private final JobLock lock;
    private final Clock clock;
    private final int stableWindowS;
    private final BooleanSupplier stopping;
    private final Runnable onVibrationChanged;
    private final Object computeMutex = new Object();
    private final Object rebuildMutex = new Object();
    private volatile boolean rebuilding;
    private volatile String rebuildTarget = "";
    private final ExecutorService rebuildExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "job-stats-rebuild");
        t.setDaemon(true);
        return t;
    });
    private final ExecutorService partialExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "job-stats-partial");
        t.setDaemon(true);
        return t;
    });
    private final AtomicBoolean drainQueued = new AtomicBoolean(false);

    public StatsJob(StatsStore store, WorkerHeartbeat heartbeat, WorkerHeartbeat rebuildBeat,
                    JobLock lock, Clock clock, int stableWindowS, BooleanSupplier stopping) {
        this(store, heartbeat, rebuildBeat, lock, clock, stableWindowS, stopping, () -> {});
    }

    public StatsJob(StatsStore store, WorkerHeartbeat heartbeat, WorkerHeartbeat rebuildBeat,
                    JobLock lock, Clock clock, int stableWindowS, BooleanSupplier stopping,
                    Runnable onVibrationChanged) {
        this.store = store;
        this.heartbeat = heartbeat;
        this.rebuildBeat = rebuildBeat;
        this.lock = lock;
        this.clock = clock;
        this.stableWindowS = Math.max(0, stableWindowS);
        this.stopping = stopping;
        this.onVibrationChanged = onVibrationChanged == null ? () -> {} : onVibrationChanged;
    }

    public void starting() {
        heartbeat.beat("starting", null, true);
        try {
            ensureEngineSwitchProfile();
        } catch (RuntimeException ex) {
            log.warn("Java 엔진 전환 통계 기준 준비 실패(다음 기동 때 다시 시도): {}", ex.toString());
        }
    }

    /**
     * Phase D3 ②: Python 계산값과 Java 계산값이 한 이력에 섞이지 않도록, 처음 한 번만 현재 활성 기준과 같은 설정으로
     * 새 통계 기준(메모 {@value #ENGINE_SWITCH_NOTE})을 만들어 활성화하고 전체 재집계를 건다.
     * 이름 잠금 안에서 메모 존재 여부를 다시 보므로 여러 프로세스가 동시에 떠도 한 번만 만든다.
     */
    void ensureEngineSwitchProfile() {
        if (store.hasStatProfileWithNote(ENGINE_SWITCH_NOTE)) return;
        Optional<Boolean> created = lock.run(LOCK_ENGINE_SWITCH, 0, () -> {
            if (store.hasStatProfileWithNote(ENGINE_SWITCH_NOTE)) return false;
            Map<String, Object> base = store.getActiveStatProfile() != null
                ? store.getActiveStatProfile().settings()
                : VibrationEngine.defaultStatProfileSettings(DspSettings.fromSaved(store::getSetting, mac -> null));
            long pid = store.createStatProfile(base, ENGINE_SWITCH_NOTE, true);
            log.info("통계 기준 {} 생성(메모 '{}') → 전체 재집계 시작", pid, ENGINE_SWITCH_NOTE);
            return true;
        });
        if (created.orElse(false)) {
            // 초음파는 기준 버전이 없으므로 함께 다시 계산해 전부 Java 값으로 맞춘다.
            if (!triggerRebuildAsync("all")) log.warn("엔진 전환 전체 재집계를 시작하지 못했습니다(이미 진행 중).");
        }
    }

    /** 갱신 시각 문자열의 시 단위 앞부분(YYYY-MM-DD HH). 비어 있으면 "". */
    static String hourPrefix(String stamp) {
        if (stamp == null || stamp.isEmpty()) return "";
        String t = stamp.replace('T', ' ');
        return t.length() >= 13 ? t.substring(0, 13) : t;
    }

    /** 재집계 진행 상태와 진동·초음파 최근 통계 갱신 시각을 반환한다. */
    public Map<String, Object> status() {
        String vibeAt = store.getStatMeta("stat_meta", "updated_at");
        String ultraAt = store.getStatMeta("ultra_stat_meta", "updated_at");
        boolean reb = this.rebuilding;
        String tgt = this.rebuildTarget;
        if (!reb) {
            try {
                if (store.isNamedLockInUse(LOCK_REBUILD)) {
                    reb = true;
                    tgt = store.findRebuildTargetFromHeartbeat();
                }
            } catch (Exception ex) {
                log.warn("stats rebuild lock check failed: {}", ex.toString());
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("rebuilding", reb);
        out.put("rebuild_target", tgt);
        out.put("vibration_updated_at", vibeAt);
        out.put("ultrasonic_updated_at", ultraAt);
        long pending = 0;
        try {
            pending = store.countRecompute();
        } catch (Exception ex) {
            log.warn("stats recompute queue check failed: {}", ex.toString());
        }
        out.put("recompute_pending", pending);
        return out;
    }

    /** 주기 스케줄러 1회 실행: 초음파 + 진동 증분 통계를 순차 실행하고 생존 신호를 갱신한다. */
    public void runCycle() {
        if (stopping.getAsBoolean()) return;
        try {
            // Python stats_worker와 같이 시간 버킷은 정각이 지난 뒤 한 번 계산한다(매 주기 현재 시 버킷 전체 FFT 재계산 방지).
            // 초음파 dB 보정 설정이 바뀌면 시각과 상관없이 바로 전체 재계산한다.
            String hourNow = hourPrefix(PyTime.dtMs(LocalDateTime.now(clock)));
            Map<String, Object> v = Map.of();
            Map<String, Object> u = Map.of();
            if (hourPrefix(store.getStatMeta("stat_meta", "updated_at")).compareTo(hourNow) < 0) {
                v = updateVibration(false);
            }
            String stored = store.getStatMeta("ultra_stat_meta", "config_hash");
            boolean hashChanged = stored == null || !stored.equals(HourlyStats.ultraConfigHash(loadUltraConfig()));
            if (hashChanged || hourPrefix(store.getStatMeta("ultra_stat_meta", "updated_at")).compareTo(hourNow) < 0) {
                u = updateUltrasonic(hashChanged);
            }
            // 제외 규칙 변경으로 쌓인 부분 재집계(다른 프로세스가 요청했거나 즉시 처리 중 재시작된 경우 포함)
            Map<String, Object> partial = store.countRecompute() > 0 ? drainRecompute() : Map.of();
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("ultrasonic_buckets", u.getOrDefault("buckets_updated", 0));
            detail.put("vibration_buckets", v.getOrDefault("buckets_updated", 0));
            detail.put("partial_buckets", partial.getOrDefault("buckets", 0));
            heartbeat.beat("ok", detail, false);
        } catch (Exception ex) {
            log.warn("StatsJob cycle error: {}", ex.toString());
            heartbeat.beat("error", Map.of("error", String.valueOf(ex.getMessage())), true);
        }
    }

    private StatsStore.ProfileRow ensureStatProfile() {
        StatsStore.ProfileRow row = store.getActiveStatProfile();
        if (row != null) return row;
        DspSettings s = DspSettings.fromSaved(store::getSetting, mac -> null);
        Map<String, Object> def = VibrationEngine.defaultStatProfileSettings(s);
        long pid = store.createStatProfile(def, "초기 기본 진동 통계 기준 (HPF 10Hz · LPF 1000Hz)", true);
        return new StatsStore.ProfileRow(pid, def);
    }

    private UltrasonicDb.Config loadUltraConfig() {
        Map<String, Object> raw = store.getSetting(UltrasonicDb.SETTING_KEY);
        if (raw == null || raw.isEmpty()) return UltrasonicDb.defaultConfig();
        try {
            return UltrasonicDb.clean(raw);
        } catch (RuntimeException ex) {
            return UltrasonicDb.defaultConfig();
        }
    }

    private String nowMs() {
        return PyTime.dtMs(LocalDateTime.now(clock));
    }

    private static String[] hourRange(String hourStr) {
        LocalDateTime start = PyTime.parseNaive(hourStr).withMinute(0).withSecond(0).withNano(0);
        LocalDateTime end = start.plusHours(1);
        return new String[]{PyTime.dtMs(start), PyTime.dtMs(end)};
    }

    /** 초음파 매시간 버킷 재계산. {@code ultrasonic_db} 해시가 바뀌면 자동으로 전체 재계산한다. */
    public Map<String, Object> updateUltrasonic(boolean fullRebuild) {
        synchronized (computeMutex) {
            int waitS = fullRebuild ? COMPUTE_LOCK_WAIT_S : 0;
            Optional<Map<String, Object>> res = lock.run(LOCK_COMPUTE, waitS, () -> doUpdateUltrasonic(fullRebuild));
            return res.orElseGet(() -> Map.of("skipped", "busy"));
        }
    }

    private Map<String, Object> doUpdateUltrasonic(boolean fullRebuild) {
        UltrasonicDb.Config cfg = loadUltraConfig();
        String cfgHash = HourlyStats.ultraConfigHash(cfg);
        String storedHash = store.getStatMeta("ultra_stat_meta", "config_hash");
        boolean rebuild = fullRebuild || (storedHash != null && !storedHash.isEmpty() && !storedHash.equals(cfgHash));

        if (rebuild) {
            store.resetUltrasonicStats(HourlyStats.ULTRA_CURSOR_KEY);
        }
        long cursorId = store.getCursor(HourlyStats.ULTRA_CURSOR_KEY);
        Set<String> buckets = new TreeSet<>();
        long maxId = cursorId;

        while (!stopping.getAsBoolean()) {
            List<Map<String, Object>> rows = store.fetchStablePacketsAfter(maxId, stableWindowS, FETCH_BATCH, List.of("ULTRASONIC"));
            if (rows.isEmpty()) break;
            for (Map<String, Object> r : rows) {
                long id = ((Number) r.get("id")).longValue();
                if (id > maxId) maxId = id;
                try {
                    String h = PyTime.hourOf(r.get("received_at"));
                    buckets.add(r.get("mac") + "|" + h);
                } catch (RuntimeException ignored) {
                }
            }
            if (rows.size() < FETCH_BATCH) break;
        }

        int updated = 0;
        for (String key : buckets) {
            if (stopping.getAsBoolean()) break;
            int sep = key.indexOf('|');
            String mac = key.substring(0, sep);
            String hourStr = key.substring(sep + 1);
            if (applyUltraBucket(mac, hourStr, cfg)) updated++;
        }

        if (maxId > cursorId) {
            store.setCursor(HourlyStats.ULTRA_CURSOR_KEY, maxId);
        }
        String now = nowMs();
        store.setStatMeta("ultra_stat_meta", "config_hash", cfgHash);
        store.setStatMeta("ultra_stat_meta", "updated_at", now);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("target", "ultrasonic");
        out.put("full_rebuild", rebuild);
        out.put("buckets_updated", updated);
        out.put("through_id", maxId);
        out.put("updated_at", now);
        return out;
    }

    /** 진동 매시간 버킷 재계산 및 {@code device.last_measurement_id} 동기화. */
    public Map<String, Object> updateVibration(boolean fullRebuild) {
        synchronized (computeMutex) {
            int waitS = fullRebuild ? COMPUTE_LOCK_WAIT_S : 0;
            Optional<Map<String, Object>> res = lock.run(LOCK_COMPUTE, waitS, () -> doUpdateVibration(fullRebuild));
            return res.orElseGet(() -> Map.of("skipped", "busy"));
        }
    }

    private Map<String, Object> doUpdateVibration(boolean fullRebuild) {
        StatsStore.ProfileRow profile = ensureStatProfile();
        long profileId = profile.id();
        Map<String, Object> profileSettings = profile.settings();

        if (fullRebuild) {
            store.resetVibrationStats(profileId, HourlyStats.VIBE_CURSOR_KEY);
        }
        long cursorId = store.getCursor(HourlyStats.VIBE_CURSOR_KEY);
        List<String[]> bucketsList = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        long maxId = cursorId;

        while (!stopping.getAsBoolean()) {
            List<Map<String, Object>> rows = store.fetchStablePacketsAfter(maxId, stableWindowS, FETCH_BATCH, List.of("ADXL", "PIEZO"));
            if (rows.isEmpty()) break;
            for (Map<String, Object> r : rows) {
                long id = ((Number) r.get("id")).longValue();
                if (id > maxId) maxId = id;
                try {
                    String mac = String.valueOf(r.get("mac"));
                    String stype = String.valueOf(r.get("sensor_type")).toUpperCase(Locale.ROOT);
                    String h = PyTime.hourOf(r.get("received_at"));
                    String key = mac + "|" + stype + "|" + h;
                    if (seen.add(key)) bucketsList.add(new String[]{mac, stype, h});
                } catch (RuntimeException ignored) {
                }
            }
            if (rows.size() < FETCH_BATCH) break;
        }
        bucketsList.sort(Comparator.comparing((String[] a) -> a[0]).thenComparing(a -> a[1]).thenComparing(a -> a[2]));

        int updated = 0;
        Set<String> touchedMacs = new LinkedHashSet<>();
        for (String[] b : bucketsList) {
            if (stopping.getAsBoolean()) break;
            String mac = b[0], stype = b[1], hourStr = b[2];
            touchedMacs.add(mac);
            if (applyVibeBucket(profileId, profileSettings, mac, stype, hourStr)) updated++;
        }

        for (String mac : touchedMacs) {
            store.syncDeviceLastMeasurement(mac, profileId);
        }
        if (maxId > cursorId) {
            store.setCursor(HourlyStats.VIBE_CURSOR_KEY, maxId);
        }
        String now = nowMs();
        store.setStatMeta("stat_meta", "updated_at", now);
        if (updated > 0 || !touchedMacs.isEmpty()) {
            onVibrationChanged.run();
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("target", "vibration");
        out.put("profile_id", profileId);
        out.put("full_rebuild", fullRebuild);
        out.put("buckets_updated", updated);
        out.put("through_id", maxId);
        out.put("updated_at", now);
        return out;
    }

    /** 초음파 1개 시간 버킷 재계산(제외 패킷 뺀 뒤). 남는 패킷이 없으면 행 삭제 후 {@code false}. */
    private boolean applyUltraBucket(String mac, String hourStr, UltrasonicDb.Config cfg) {
        String[] range = hourRange(hourStr);
        List<Map<String, Object>> bucketRows = store.fetchUltraBucketRows(mac, range[0], range[1]);
        Map<String, Object> agg = HourlyStats.aggregateUltrasonicHour(mac, hourStr, bucketRows, cfg);
        if (agg == null) {
            store.deleteUltraStat(mac, hourStr);
            return false;
        }
        store.upsertUltraStat(agg, nowMs());
        return true;
    }

    /** 진동 1개 시간 버킷 재계산(활성 통계 기준, 제외 패킷 뺀 뒤). 남는 세트가 없으면 행 삭제 후 {@code false}. */
    private boolean applyVibeBucket(long profileId, Map<String, Object> settings, String mac, String stype, String hourStr) {
        String[] range = hourRange(hourStr);
        List<Map<String, Object>> bucketRows = store.fetchVibeBucketRows(mac, stype, range[0], range[1]);
        Map<String, Object> agg = HourlyStats.aggregateVibrationHour(profileId, mac, stype, hourStr, bucketRows, settings);
        if (agg == null) {
            store.deleteMeasurement(profileId, mac, stype, hourStr);
            return false;
        }
        store.upsertMeasurement(agg, nowMs());
        return true;
    }

    /**
     * 부분 재집계 대기열({@code stat_recompute})을 비울 때까지 처리한다. 통계 증분·전체 재집계와 같은
     * {@code stats_compute} 잠금 안에서 돌고(최대 {@value #COMPUTE_LOCK_WAIT_S}초 대기), 진동은 활성 통계 기준만 다시 계산한다.
     */
    public Map<String, Object> drainRecompute() {
        synchronized (computeMutex) {
            Optional<Map<String, Object>> res = lock.run(LOCK_COMPUTE, COMPUTE_LOCK_WAIT_S, this::doDrainRecompute);
            return res.orElseGet(() -> Map.of("skipped", "busy"));
        }
    }

    private Map<String, Object> doDrainRecompute() {
        StatsStore.ProfileRow profile = ensureStatProfile();
        UltrasonicDb.Config cfg = loadUltraConfig();
        int buckets = 0;
        int kept = 0;
        Set<String> vibMacs = new LinkedHashSet<>();
        while (!stopping.getAsBoolean()) {
            List<StatsStore.RecomputeItem> items = store.fetchRecompute(RECOMPUTE_BATCH);
            if (items.isEmpty()) break;
            for (StatsStore.RecomputeItem it : items) {
                if (stopping.getAsBoolean()) break;
                boolean ok;
                if ("ULTRASONIC".equalsIgnoreCase(it.sensorType())) {
                    ok = applyUltraBucket(it.mac(), it.hour(), cfg);
                } else {
                    ok = applyVibeBucket(profile.id(), profile.settings(), it.mac(), it.sensorType().toUpperCase(Locale.ROOT), it.hour());
                    vibMacs.add(it.mac());
                }
                if (ok) kept++;
                buckets++;
                store.ackRecompute(it);
            }
        }
        for (String mac : vibMacs) store.syncDeviceLastMeasurement(mac, profile.id());
        if (!vibMacs.isEmpty()) onVibrationChanged.run();
        if (buckets > 0) log.info("통계 부분 재집계 {}개 버킷(유지 {}, 삭제 {})", buckets, kept, buckets - kept);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("buckets", buckets);
        out.put("kept", kept);
        out.put("removed", buckets - kept);
        return out;
    }

    /**
     * 제외 규칙 변경 직후 호출: 부분 재집계를 백그라운드로 바로 시작한다(이미 예약돼 있으면 그 실행이 함께 처리).
     * 처리 도중 들어온 요청도 대기열에 남아 있으므로 실행이 끝난 뒤 남은 건이 있으면 한 번 더 돈다.
     */
    public void requestRecomputeAsync() {
        if (!drainQueued.compareAndSet(false, true)) return;
        partialExecutor.execute(() -> {
            try {
                drainRecompute();
            } catch (Exception ex) {
                log.warn("통계 부분 재집계 실패(다음 주기에 다시 시도): {}", ex.toString());
            } finally {
                drainQueued.set(false);
            }
            try {
                if (store.countRecompute() > 0 && !stopping.getAsBoolean()) requestRecomputeAsync();
            } catch (Exception ignored) {
                // 다음 StatsJob 주기에서 처리
            }
        });
    }

    /** 처리 대기 중인 부분 재집계 버킷 수. */
    public long pendingRecompute() {
        return store.countRecompute();
    }

    /**
     * 비동기 전체 재집계({@code vibration|ultrasonic|all})를 1건 시작한다.
     * 이미 진행 중이면(같은 프로세스 또는 다른 프로세스의 {@code stats_rebuild} 잠금) {@code false}.
     */
    public boolean triggerRebuildAsync(String target) {
        String t = target == null ? "all" : target.strip().toLowerCase(Locale.ROOT);
        if (!t.equals("vibration") && !t.equals("ultrasonic") && !t.equals("all")) {
            throw new IllegalArgumentException("target은 vibration, ultrasonic, all 중 하나여야 합니다");
        }
        synchronized (rebuildMutex) {
            if (rebuilding) return false;
            rebuilding = true;
            rebuildTarget = t;
        }
        CountDownLatch acquired = new CountDownLatch(1);
        AtomicBoolean gotLock = new AtomicBoolean(false);
        rebuildExecutor.execute(() -> {
            try {
                Optional<Boolean> ran = lock.run(LOCK_REBUILD, 0, () -> {
                    gotLock.set(true);
                    acquired.countDown();
                    rebuildBeat.beat("running", Map.of("target", t), true);
                    try {
                        if ("all".equals(t) || "ultrasonic".equals(t)) {
                            updateUltrasonic(true);
                        }
                        if ("all".equals(t) || "vibration".equals(t)) {
                            updateVibration(true);
                        }
                        rebuildBeat.beat("idle", Map.of("last_target", t), true);
                    } catch (Exception ex) {
                        log.error("Stats rebuild failed (target={})", t, ex);
                        rebuildBeat.beat("error", Map.of("target", t, "error", String.valueOf(ex.getMessage())), true);
                    }
                    return true;
                });
                if (ran.isEmpty()) {
                    acquired.countDown();
                }
            } finally {
                acquired.countDown();
                synchronized (rebuildMutex) {
                    rebuilding = false;
                    rebuildTarget = "";
                }
            }
        });
        try {
            acquired.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
        return gotLock.get();
    }

    public void shutdown() {
        rebuildExecutor.shutdownNow();
        partialExecutor.shutdownNow();
    }
}
