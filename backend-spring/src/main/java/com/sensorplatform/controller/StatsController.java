package com.sensorplatform.controller;

import com.sensorplatform.client.InternalApiClient;
import com.sensorplatform.error.ApiException;
import com.sensorplatform.mapper.StatsMapper;
import com.sensorplatform.security.AppUserPrincipal;
import com.sensorplatform.service.AccessControlService;
import com.sensorplatform.service.AuditService;
import com.sensorplatform.service.SettingStore;
import com.sensorplatform.stats.StatsService;
import com.sensorplatform.support.Values;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 통합 통계 대시보드 · 기준 설정 · 재집계 API (/api/stats, API 명세 1.8). */
@RestController
@RequestMapping("/api/stats")
public class StatsController {

    private static final Set<String> REBUILD_TARGETS = Set.of("vibration", "ultrasonic", "all");

    private final StatsService stats;
    private final StatsMapper statsMapper;
    private final AccessControlService access;
    private final InternalApiClient internal;
    private final SettingStore settings;
    private final AuditService audit;
    private final TransactionTemplate tx;

    public StatsController(
            StatsService stats,
            StatsMapper statsMapper,
            AccessControlService access,
            InternalApiClient internal,
            SettingStore settings,
            AuditService audit,
            TransactionTemplate tx) {
        this.stats = stats;
        this.statsMapper = statsMapper;
        this.access = access;
        this.internal = internal;
        this.settings = settings;
        this.audit = audit;
        this.tx = tx;
    }

    /** 진동·초음파 통계 최종 갱신 시각, 활성 프로파일 ID, Compute-AI 재집계 진행 상태를 조회한다. */
    @GetMapping("/status")
    public Map<String, Object> status() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("vibrationUpdatedAt", stats.metaValue("stat_meta"));
        out.put("ultrasonicUpdatedAt", stats.metaValue("ultra_stat_meta"));
        out.put("activeProfileId", stats.activeProfileId());
        try {
            Map<String, Object> s = internal.callCompute(HttpMethod.GET, "/internal/stats/status", null, Duration.ofSeconds(4));
            out.put("rebuilding", Boolean.TRUE.equals(s.get("rebuilding")));
            out.put("rebuildTarget", s.getOrDefault("rebuild_target", ""));
            out.put("computeAvailable", true);
        } catch (ApiException ex) {
            out.put("rebuilding", null);
            out.put("rebuildTarget", "");
            out.put("computeAvailable", false);
        }
        return out;
    }

    /** 진동 SRSS 통계 대시보드(요약·최신값·시간/일별 시계열·활성 기준)를 조회한다. */
    @GetMapping("/vibration")
    public Map<String, Object> vibration(
            @AuthenticationPrincipal AppUserPrincipal user,
            @RequestParam(defaultValue = "24h") String period,
            @RequestParam(defaultValue = "") String mac,
            @RequestParam(defaultValue = "") String bucket) {
        return stats.vibrationDashboard(user, period, mac, bucket);
    }

    /** 초음파 dB·ΔdB 통계 대시보드(기준 기간·요약·최신값·롤업 시계열)를 조회한다. */
    @GetMapping("/ultrasonic")
    public Map<String, Object> ultrasonic(
            @AuthenticationPrincipal AppUserPrincipal user,
            @RequestParam(defaultValue = "24h") String period,
            @RequestParam(defaultValue = "") String mac,
            @RequestParam(defaultValue = "") String bucket) {
        return stats.ultrasonicDashboard(user, period, mac, bucket);
    }

    /** 초음파 기준 기간 설정({@code days}, MAC별 {@code starts})을 권한 스코프로 필터링해 조회한다. */
    @GetMapping("/ultrasonic/baseline")
    public Map<String, Object> getBaseline(@AuthenticationPrincipal AppUserPrincipal user) {
        Map<String, Object> b = stats.baselineSetting();
        if (!user.isAdmin()) {
            // 다른 현장 센서의 기준 시작 시각은 보여주지 않는다
            Set<String> allowed = access.allowedMacs(user);
            Map<String, Object> starts = Values.asMap(b.get("starts"));
            if (starts != null) starts.keySet().retainAll(allowed);
        }
        return b;
    }

    /** 초음파 기준 기간 일수(ADMIN) 또는 MAC별 기준 시작점({@code reset|auto}, 운영자 이상)을 변경한다. */
    @PutMapping("/ultrasonic/baseline")
    public Map<String, Object> putBaseline(
            @AuthenticationPrincipal AppUserPrincipal user,
            @RequestBody Map<String, Object> body,
            HttpServletRequest req) {
        stats.updateBaseline(user, body);
        Map<String, Object> detail = new LinkedHashMap<>(body);
        audit.record(user, "ULTRA_BASELINE_UPDATE", Values.normalizeMac(Values.str(body.get("mac"))), detail, req);
        return getBaseline(user);
    }

    /** 저장된 진동 통계 계산 기준({@code stat_profile}) 목록과 활성/최신 프로파일 ID를 조회한다. */
    @GetMapping("/vibration/profiles")
    public Map<String, Object> profiles() {
        return stats.profiles();
    }

    /**
     * 새 진동 통계 기준 저장 + 즉시 활성화 + 진동 전체 재집계.
     * 검증은 compute-ai(단일 출처). 재집계 중이면 409(기준이 섞이지 않도록 저장 전에 거절).
     */
    @PostMapping("/vibration/profiles")
    public ResponseEntity<Map<String, Object>> createProfile(
            @AuthenticationPrincipal AppUserPrincipal user,
            @RequestBody Map<String, Object> body,
            HttpServletRequest req) {
        access.requireAdmin(user);
        Map<String, Object> st = internal.callCompute(HttpMethod.GET, "/internal/stats/status", null, Duration.ofSeconds(4));
        if (Boolean.TRUE.equals(st.get("rebuilding"))) {
            throw ApiException.conflict("STATS_REBUILDING", "통계를 다시 계산하는 중입니다. 끝난 뒤 저장하세요.");
        }
        String note = Values.str(body.get("note"));
        if (note.length() > 200) throw ApiException.badRequest("메모는 200자 이하여야 합니다.");
        Map<String, Object> checked = internal.callCompute(
            HttpMethod.POST, "/internal/compute/validate",
            Map.of("kind", "stat_profile", "value", body.getOrDefault("settings", Map.of())), Duration.ofSeconds(5));
        String json = settings.toJson(checked.get("value"));

        Long id = tx.execute(status -> {
            Map<String, Object> param = new HashMap<>();
            param.put("settings", json);
            param.put("note", note);
            statsMapper.insertStatProfile(param);
            long newId = ((Number) param.get("id")).longValue();
            settings.put("stat_profile_active", Map.of("id", newId));
            return newId;
        });

        boolean rebuildStarted;
        try {
            internal.callCompute(HttpMethod.POST, "/internal/stats/rebuild", Map.of("target", "vibration"), Duration.ofSeconds(5));
            rebuildStarted = true;
        } catch (ApiException ex) {
            rebuildStarted = false;
        }
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("profileId", id);
        detail.put("summary", checked.get("summary"));
        detail.put("rebuildStarted", rebuildStarted);
        audit.record(user, "STAT_PROFILE_CREATE", "", detail, req);

        Map<String, Object> out = new LinkedHashMap<>(stats.profiles());
        out.put("createdId", id);
        out.put("rebuildStarted", rebuildStarted);
        return ResponseEntity.status(HttpStatus.CREATED).body(out);
    }

    /** Compute-AI에 진동/초음파/전체 통계 비동기 재집계(202 Accepted)를 요청하고 감사 로그를 남긴다(ADMIN 전용). */
    @PostMapping("/rebuild")
    public ResponseEntity<Map<String, Object>> rebuild(
            @AuthenticationPrincipal AppUserPrincipal user,
            @RequestBody(required = false) Map<String, Object> body,
            HttpServletRequest req) {
        access.requireAdmin(user);
        String target = body == null ? "all" : Values.str(body.getOrDefault("target", "all")).toLowerCase();
        if (!REBUILD_TARGETS.contains(target)) {
            throw ApiException.badRequest("target은 vibration, ultrasonic, all 중 하나여야 합니다.");
        }
        Map<String, Object> res = internal.callCompute(
            HttpMethod.POST, "/internal/stats/rebuild", Map.of("target", target), Duration.ofSeconds(5));
        audit.record(user, "STATS_REBUILD", "", Map.of("target", target), req);
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(res);
    }
}
