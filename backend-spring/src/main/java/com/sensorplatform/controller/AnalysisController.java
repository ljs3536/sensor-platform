package com.sensorplatform.controller;

import com.sensorplatform.client.InternalApiClient;
import com.sensorplatform.error.ApiException;
import com.sensorplatform.mapper.DeviceMapper;
import com.sensorplatform.mapper.PacketMapper;
import com.sensorplatform.security.AppUserPrincipal;
import com.sensorplatform.service.AccessControlService;
import com.sensorplatform.service.AuditService;
import com.sensorplatform.service.PacketAccessService;
import com.sensorplatform.service.SettingStore;
import com.sensorplatform.support.Values;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpMethod;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 데이터 분석 API (/api/analysis, API 명세 1.6).
 *
 * - 신호 계산은 packetIds만 compute-ai에 넘긴다(Spring은 HEX를 디코드하지 않음).
 * - 분석 기본값·보정 설정의 기본값과 검증 규칙은 compute-ai가 단일 출처다(/internal/compute/defaults, /validate).
 *   저장 자체는 Spring이 app_setting에 한다.
 */
@RestController
@RequestMapping("/api/analysis")
public class AnalysisController {

    private static final Logger log = LoggerFactory.getLogger(AnalysisController.class);

    static final String KEY_ULTRASONIC_DB = "ultrasonic_db";
    static final String KEY_MEMS_CORRECTION = "mems_correction";
    static final String KEY_MEMS_SCALE = "mems_lsb_scale";

    private static final Set<String> VIBRATION_TYPES = Set.of("PIEZO", "ADXL");
    private static final Set<String> ULTRASONIC_TYPES = Set.of("ULTRASONIC");
    private static final Set<String> ALL_TYPES = Set.of("PIEZO", "ADXL", "ULTRASONIC");
    private static final int MAX_VIBRATION_PACKETS = 1500;
    private static final int MAX_VIBRATION_GROUPS = 500;
    private static final int MAX_ULTRASONIC_PACKETS = 500;

    private final DeviceMapper deviceMapper;
    private final PacketMapper packetMapper;
    private final AccessControlService access;
    private final PacketAccessService packets;
    private final InternalApiClient internal;
    private final SettingStore settings;
    private final AuditService audit;

    public AnalysisController(
            DeviceMapper deviceMapper,
            PacketMapper packetMapper,
            AccessControlService access,
            PacketAccessService packets,
            InternalApiClient internal,
            SettingStore settings,
            AuditService audit) {
        this.deviceMapper = deviceMapper;
        this.packetMapper = packetMapper;
        this.access = access;
        this.packets = packets;
        this.internal = internal;
        this.settings = settings;
        this.audit = audit;
    }

    // ---------------- 기본값 ----------------
    /** Compute-AI에서 진동·초음파 분석 및 보정 설정의 기본값·스키마를 조회해 그대로 반환한다. */
    @GetMapping("/defaults")
    public Map<String, Object> defaults() {
        return internal.callCompute(HttpMethod.GET, "/internal/compute/defaults", null, Duration.ofSeconds(5));
    }

    // ---------------- 수신 세트·패킷 목록 ----------------
    /**
     * 데이터 분석 화면용 수신 세트(ADXL 3축 묶음) 또는 개별 패킷(PIEZO/ULTRASONIC) 목록을 조회한다.
     * <p>
     * MAC 접근 권한을 검증한 뒤, {@code sensorType}이 생략되면 장치의 최근 센서 종류({@code last_sensor})로 추론한다.
     */
    @GetMapping("/sets")
    public Map<String, Object> sets(
            @AuthenticationPrincipal AppUserPrincipal user,
            @RequestParam(defaultValue = "") String mac,
            @RequestParam(defaultValue = "") String sensorType,
            @RequestParam(defaultValue = "") String start,
            @RequestParam(defaultValue = "") String end,
            @RequestParam(defaultValue = "") String source,
            @RequestParam(defaultValue = "50") int limit) {
        String norm = Values.requireMac(mac);
        access.requireMacAccess(user, norm);
        String type = Values.normalizeMac(sensorType);
        if (type.isEmpty()) {
            String last = deviceMapper.findLastSensorByMac(norm);
            String guess = Values.normalizeMac(last);
            type = guess.startsWith("ADXL") ? "ADXL" : guess.startsWith("PIEZO") ? "PIEZO" : guess.startsWith("ULTRA") ? "ULTRASONIC" : "ADXL";
        }
        if (!ALL_TYPES.contains(type)) {
            throw ApiException.badRequest("sensorType은 PIEZO, ADXL, ULTRASONIC 중 하나여야 합니다.");
        }
        int safeLimit = Math.max(1, Math.min(500, limit));
        String startAt = Values.dateParam(start, false, "start");
        String endAt = Values.dateParam(end, true, "end");
        String srcFilter = source.isBlank() ? null : ("realtime".equalsIgnoreCase(source.trim()) ? "" : source.trim().toLowerCase());

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("mac", norm);
        out.put("sensorType", type);
        if ("ADXL".equals(type)) {
            List<Map<String, Object>> rows = packetMapper.selectAdxlSets(
                norm, type, startAt, endAt, srcFilter, safeLimit * 3, safeLimit);
            for (Map<String, Object> r : rows) {
                List<Object> ids = new ArrayList<>();
                for (String k : List.of("xId", "yId", "zId")) {
                    if (r.get(k) != null) ids.add(r.get(k));
                }
                r.put("packetIds", ids);
                r.put("complete", r.get("xId") != null && r.get("yId") != null && r.get("zId") != null);
            }
            out.put("sets", rows);
        } else {
            out.put("packets", packetMapper.selectPacketsForAnalysis(
                norm, type, startAt, endAt, srcFilter, safeLimit));
        }
        return out;
    }

    // ---------------- 신호 계산 위임 ----------------
    /**
     * 진동 RAW/FFT/PSD 계산.
     * - packetIds: 지금 세트(또는 패킷) 하나.
     * - groups + index: 화면 목록 순서의 세트 묶음과 지금 묶음 번호. FFT Linear Averaging · 다중 패킷 PSD 누적 범위로 쓴다.
     */
    @PostMapping("/vibration")
    public Map<String, Object> vibration(
            @AuthenticationPrincipal AppUserPrincipal user,
            @RequestBody Map<String, Object> body) {
        Map<String, Object> req = vibrationRequest(user, body, false);
        if (body.get("mode") != null) req.put("mode", Values.str(body.get("mode")));
        Object idx = body.get("index");
        req.put("index", idx instanceof Number n ? n.intValue() : 0);
        return internal.callCompute(HttpMethod.POST, "/internal/compute/vibration", req, Duration.ofSeconds(45));
    }

    /** 세트(MEMS)/패킷(PIEZO)마다 Welch PSD 속도 RMS 시간 이력. body: groups, options. */
    @PostMapping("/vibration/history")
    public Map<String, Object> vibrationHistory(
            @AuthenticationPrincipal AppUserPrincipal user,
            @RequestBody Map<String, Object> body) {
        Map<String, Object> req = vibrationRequest(user, body, true);
        return internal.callCompute(HttpMethod.POST, "/internal/compute/vibration-history", req, Duration.ofSeconds(90));
    }

    /** 분석 데이터 ZIP(CSV 4종 + 설정 JSON). 응답의 contentBase64를 브라우저가 파일로 저장한다. */
    @PostMapping("/vibration/export")
    public Map<String, Object> vibrationExport(
            @AuthenticationPrincipal AppUserPrincipal user,
            @RequestBody Map<String, Object> body,
            HttpServletRequest httpReq) {
        Map<String, Object> req = vibrationRequest(user, body, true);
        Map<String, Object> res = internal.callCompute(HttpMethod.POST, "/internal/compute/vibration-export", req, Duration.ofSeconds(120));
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("sets", ((List<?>) req.get("groups")).size());
        detail.put("good", res.get("good"));
        detail.put("file", res.get("filename"));
        audit.record(user, "ANALYSIS_EXPORT", Values.str(res.get("mac")), detail, httpReq);
        return res;
    }

    /** packetIds/groups 권한·종류 검증 후 compute 요청 본문을 만든다. 모든 패킷은 한 MAC·한 종류여야 한다. */
    private Map<String, Object> vibrationRequest(AppUserPrincipal user, Map<String, Object> body, boolean groupsRequired) {
        List<List<Long>> groups = new ArrayList<>();
        Object rawGroups = body.get("groups");
        if (rawGroups instanceof List<?> list) {
            for (Object g : list) {
                List<Long> ids = Values.longList(g, "groups[]");
                if (!ids.isEmpty()) groups.add(ids);
            }
        } else if (rawGroups != null) {
            throw ApiException.badRequest("groups는 packetId 배열의 배열이어야 합니다.");
        }
        List<Long> current = Values.longList(body.get("packetIds"), "packetIds");
        if (groups.isEmpty()) {
            if (groupsRequired || current.isEmpty()) {
                throw ApiException.badRequest(groupsRequired ? "groups가 필요합니다." : "packetIds 또는 groups가 필요합니다.");
            }
            groups.add(current);
        }
        if (groups.size() > MAX_VIBRATION_GROUPS) {
            throw ApiException.badRequest("한 번에 최대 " + MAX_VIBRATION_GROUPS + "세트까지 계산합니다.");
        }
        List<Long> flat = new ArrayList<>();
        for (List<Long> g : groups) {
            if (g.size() > 3) throw ApiException.badRequest("세트 하나는 패킷 3개(X/Y/Z) 이하여야 합니다.");
            for (Long id : g) if (!flat.contains(id)) flat.add(id);
        }
        List<PacketAccessService.PacketRef> refs = packets.requirePackets(user, flat, VIBRATION_TYPES, MAX_VIBRATION_PACKETS);
        Set<String> macs = PacketAccessService.macsOf(refs);
        Set<String> types = new java.util.HashSet<>();
        for (PacketAccessService.PacketRef r : refs) types.add(r.sensorType());
        if (macs.size() > 1 || types.size() > 1) {
            throw ApiException.badRequest("한 번에는 같은 센서(MAC)·같은 종류의 패킷만 계산할 수 있습니다.");
        }
        Map<String, Object> req = new LinkedHashMap<>();
        if (!current.isEmpty()) req.put("packetIds", current);
        req.put("groups", groups);
        req.put("options", body.get("options") instanceof Map<?, ?> ? body.get("options") : Map.of());
        return req;
    }

    /** 초음파 FFT·dB 스펙트럼 분석을 검증된 {@code packetIds}로 Compute-AI에 위임한다. */
    @PostMapping("/ultrasonic")
    public Map<String, Object> ultrasonic(
            @AuthenticationPrincipal AppUserPrincipal user,
            @RequestBody Map<String, Object> body) {
        List<Long> ids = Values.longList(body.get("packetIds"), "packetIds");
        packets.requirePackets(user, ids, ULTRASONIC_TYPES, MAX_ULTRASONIC_PACKETS);
        return internal.callCompute(
            HttpMethod.POST, "/internal/compute/ultrasonic", Map.of("packetIds", ids), Duration.ofSeconds(10));
    }

    // ---------------- 초음파 dB SPL 보정 ----------------
    /**
     * 초음파 dB SPL 환산 보정 설정과 계산 공식을 조회한다.
     * <p>
     * Compute-AI가 장애 상태여도 {@code app_setting}에 저장된 설정을 폴백 반환하여 설정 화면이 깨지지 않게 한다.
     */
    @GetMapping("/ultrasonic-db")
    public Map<String, Object> getUltrasonicDb() {
        Map<String, Object> stored = settings.getMap(KEY_ULTRASONIC_DB);
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            Map<String, Object> d = internal.callCompute(HttpMethod.GET, "/internal/compute/defaults", null, Duration.ofSeconds(5));
            Map<String, Object> us = Values.asMap(d.get("ultrasonicDb"));
            if (us != null) out.putAll(us);
            out.put("computeAvailable", true);
        } catch (ApiException ex) {
            out.put("config", stored);
            out.put("computeAvailable", false);
        }
        out.put("saved", stored != null);
        return out;
    }

    /**
     * 초음파 dB SPL 보정 설정을 Compute-AI로 검증 후 {@code app_setting}에 저장한다(ADMIN 전용).
     * <p>
     * 저장 후 Ingestor 설정 리로드와 Compute-AI 초음파 통계 재집계(rebuild)를 비차단 통지한다.
     */
    @PutMapping("/ultrasonic-db")
    public Map<String, Object> putUltrasonicDb(
            @AuthenticationPrincipal AppUserPrincipal user,
            @RequestBody Map<String, Object> body,
            HttpServletRequest req) {
        access.requireAdmin(user);
        Object value = body.containsKey("config") ? body.get("config") : body;
        Map<String, Object> checked = validate(KEY_ULTRASONIC_DB, value);
        Object clean = checked.get("value");
        settings.put(KEY_ULTRASONIC_DB, clean);

        boolean ingestorReloaded = notify(() -> internal.callIngestor(
            HttpMethod.POST, "/internal/ingestor/reload-config", Map.of(), Duration.ofSeconds(5)), "ingestor reload-config");
        boolean rebuildStarted = notify(() -> internal.callCompute(
            HttpMethod.POST, "/internal/stats/rebuild", Map.of("target", "ultrasonic"), Duration.ofSeconds(5)), "compute stats rebuild");

        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("config", clean);
        detail.put("ingestorReloaded", ingestorReloaded);
        detail.put("statsRebuildStarted", rebuildStarted);
        audit.record(user, "ULTRASONIC_DB_UPDATE", "", detail, req);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("config", clean);
        out.put("formula", checked.get("formula"));
        out.put("ingestorReloaded", ingestorReloaded);
        out.put("statsRebuildStarted", rebuildStarted);
        return out;
    }

    // ---------------- MEMS 보정 · g/LSB 스케일 ----------------
    /** MEMS 주파수·감도 보정 및 {@code g/LSB} 스케일 설정을 조회한다(Compute-AI 장애 시 DB 폴백). */
    @GetMapping("/mems-correction")
    public Map<String, Object> getMems() {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            Map<String, Object> d = internal.callCompute(HttpMethod.GET, "/internal/compute/defaults", null, Duration.ofSeconds(5));
            Map<String, Object> mems = Values.asMap(d.get("mems"));
            if (mems != null) out.putAll(mems);
            out.put("computeAvailable", true);
        } catch (ApiException ex) {
            Map<String, Object> scale = settings.getMap(KEY_MEMS_SCALE);
            out.put("correction", settings.getMap(KEY_MEMS_CORRECTION));
            out.put("g_per_lsb", scale == null ? null : scale.get("g_per_lsb"));
            out.put("computeAvailable", false);
        }
        return out;
    }

    /** MEMS 보정 계수 및 {@code g/LSB} 스케일을 Compute-AI로 검증 후 저장하고 감사 로그를 남긴다(ADMIN 전용). */
    @PutMapping("/mems-correction")
    public Map<String, Object> putMems(
            @AuthenticationPrincipal AppUserPrincipal user,
            @RequestBody Map<String, Object> body,
            HttpServletRequest req) {
        access.requireAdmin(user);
        Object corrIn = body.get("correction");
        Object scaleIn = body.containsKey("gPerLsb") ? body.get("gPerLsb") : body.get("g_per_lsb");
        if (corrIn == null && scaleIn == null) {
            throw ApiException.badRequest("correction 또는 gPerLsb 중 하나 이상이 필요합니다.");
        }
        Object corr = corrIn == null ? null : validate(KEY_MEMS_CORRECTION, corrIn).get("value");
        Object scale = scaleIn == null ? null : validate(KEY_MEMS_SCALE, Map.of("g_per_lsb", scaleIn)).get("value");
        if (corr != null) settings.put(KEY_MEMS_CORRECTION, corr);
        if (scale != null) settings.put(KEY_MEMS_SCALE, scale);

        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("correction", corr);
        detail.put("scale", scale);
        audit.record(user, "MEMS_CORRECTION_UPDATE", "", detail, req);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("correction", corr != null ? corr : settings.getMap(KEY_MEMS_CORRECTION));
        Map<String, Object> savedScale = scale != null ? Values.asMap(scale) : settings.getMap(KEY_MEMS_SCALE);
        out.put("g_per_lsb", savedScale == null ? null : savedScale.get("g_per_lsb"));
        out.put("note", "진동 통계는 통계 계산 기준(stat_profile) 버전에 저장된 값으로 계산됩니다. 통계에 반영하려면 새 기준을 저장하세요.");
        return out;
    }

    /** Compute-AI {@code /internal/compute/validate}로 보정 설정 값의 유효성을 검증한다. */
    private Map<String, Object> validate(String kind, Object value) {
        Map<String, Object> reqBody = new LinkedHashMap<>();
        reqBody.put("kind", kind);
        reqBody.put("value", value);
        return internal.callCompute(HttpMethod.POST, "/internal/compute/validate", reqBody, Duration.ofSeconds(5));
    }

    /** 내부 서비스 후속 통지(설정 리로드·통계 재집계)를 실행하고 실패 시 경고만 남기고 {@code false}를 반환한다. */
    private boolean notify(Runnable call, String label) {
        try {
            call.run();
            return true;
        } catch (ApiException ex) {
            log.warn("{} 실패(설정은 저장됨): {}", label, ex.getMessage());
            return false;
        }
    }
}
