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
    private static final int MAX_VIBRATION_PACKETS = 300;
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
    @GetMapping("/defaults")
    public Map<String, Object> defaults() {
        return internal.callCompute(HttpMethod.GET, "/internal/compute/defaults", null, Duration.ofSeconds(5));
    }

    // ---------------- 수신 세트·패킷 목록 ----------------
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
    @PostMapping("/vibration")
    public Map<String, Object> vibration(
            @AuthenticationPrincipal AppUserPrincipal user,
            @RequestBody Map<String, Object> body) {
        List<Long> ids = Values.longList(body.get("packetIds"), "packetIds");
        packets.requirePackets(user, ids, VIBRATION_TYPES, MAX_VIBRATION_PACKETS);
        Map<String, Object> req = new LinkedHashMap<>();
        req.put("packetIds", ids);
        req.put("options", body.get("options") instanceof Map<?, ?> ? body.get("options") : Map.of());
        if (body.get("mode") != null) req.put("mode", Values.str(body.get("mode")));
        return internal.callCompute(HttpMethod.POST, "/internal/compute/vibration", req, Duration.ofSeconds(15));
    }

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

    private Map<String, Object> validate(String kind, Object value) {
        Map<String, Object> reqBody = new LinkedHashMap<>();
        reqBody.put("kind", kind);
        reqBody.put("value", value);
        return internal.callCompute(HttpMethod.POST, "/internal/compute/validate", reqBody, Duration.ofSeconds(5));
    }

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
