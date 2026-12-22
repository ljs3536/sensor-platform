package com.sensorplatform.analysis.service.impl;

import com.sensorplatform.analysis.dto.AnalysisRequest;
import com.sensorplatform.analysis.dto.AnalysisSetsResponse;
import com.sensorplatform.analysis.dto.MemsCorrectionRequest;
import com.sensorplatform.analysis.mapper.PacketMapper;
import com.sensorplatform.analysis.service.AnalysisService;
import com.sensorplatform.analysis.service.DspService;
import com.sensorplatform.analysis.service.PacketAccessService;
import com.sensorplatform.analysis.vo.AdxlSetVO;
import com.sensorplatform.analysis.vo.AnalysisSearchVO;
import com.sensorplatform.analysis.vo.PacketRefVO;
import com.sensorplatform.common.dto.OkResponse;
import com.sensorplatform.common.error.ApiException;
import com.sensorplatform.common.security.AppUserPrincipal;
import com.sensorplatform.common.support.Values;
import com.sensorplatform.device.mapper.DeviceMapper;
import com.sensorplatform.dsp.VibrationEngine;
import com.sensorplatform.stats.dto.StatProfileRequest;
import com.sensorplatform.stats.job.StatsJob;
import com.sensorplatform.stats.service.StatsService;
import com.sensorplatform.system.service.AuditService;
import com.sensorplatform.system.service.SettingStore;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;

/** {@link AnalysisService} 구현. */
@Service("analysisService")
public class AnalysisServiceImpl implements AnalysisService {

    private static final Set<String> VIBRATION_TYPES = Set.of("PIEZO", "ADXL");
    private static final Set<String> ALL_TYPES = Set.of("PIEZO", "ADXL", "ULTRASONIC");
    private static final int MAX_VIBRATION_PACKETS = 1500;
    private static final int MAX_VIBRATION_GROUPS = 500;

    private final DeviceMapper deviceMapper;
    private final PacketMapper packetMapper;
    private final PacketAccessService packets;
    private final DspService dsp;
    private final StatsService stats;
    private final StatsJob statsJob;
    private final SettingStore settings;
    private final AuditService audit;

    public AnalysisServiceImpl(DeviceMapper deviceMapper, PacketMapper packetMapper, PacketAccessService packets,
                               DspService dsp, StatsService stats, StatsJob statsJob, SettingStore settings, AuditService audit) {
        this.deviceMapper = deviceMapper;
        this.packetMapper = packetMapper;
        this.packets = packets;
        this.dsp = dsp;
        this.stats = stats;
        this.statsJob = statsJob;
        this.settings = settings;
        this.audit = audit;
    }

    @Override
    public AnalysisSetsResponse listSets(String mac, String sensorType, String start, String end, String source, int limit) {
        String type = Values.normalizeMac(sensorType);
        if (type.isEmpty()) {
            String guess = Values.normalizeMac(deviceMapper.findLastSensorByMac(mac));
            type = guess.startsWith("ADXL") ? "ADXL" : guess.startsWith("PIEZO") ? "PIEZO" : guess.startsWith("ULTRA") ? "ULTRASONIC" : "ADXL";
        }
        if (!ALL_TYPES.contains(type)) {
            throw ApiException.badRequest("sensorType은 PIEZO, ADXL, ULTRASONIC 중 하나여야 합니다.");
        }
        int safeLimit = Math.max(1, Math.min(500, limit));
        AnalysisSearchVO search = new AnalysisSearchVO();
        search.setMac(mac);
        search.setSensorType(type);
        search.setStartAt(Values.dateParam(start, false, "start"));
        search.setEndAt(Values.dateParam(end, true, "end"));
        search.setSource(source.isBlank() ? null : ("realtime".equalsIgnoreCase(source.trim()) ? "" : source.trim().toLowerCase()));
        search.setLimit(safeLimit);

        AnalysisSetsResponse out = new AnalysisSetsResponse();
        out.setMac(mac);
        out.setSensorType(type);
        if ("ADXL".equals(type)) {
            search.setInnerLimit(safeLimit * 3);
            List<AdxlSetVO> rows = packetMapper.selectAdxlSets(search);
            for (AdxlSetVO r : rows) {
                List<Long> ids = new ArrayList<>();
                if (r.getXId() != null) ids.add(r.getXId());
                if (r.getYId() != null) ids.add(r.getYId());
                if (r.getZId() != null) ids.add(r.getZId());
                r.setPacketIds(ids);
                r.setComplete(r.getXId() != null && r.getYId() != null && r.getZId() != null);
            }
            out.setSets(rows);
        } else {
            out.setPackets(packetMapper.selectPacketsForAnalysis(search));
        }
        return out;
    }

    @Override
    public Map<String, Object> vibrationRequest(AppUserPrincipal user, AnalysisRequest body, boolean groupsRequired) {
        List<List<Long>> groups = new ArrayList<>();
        Object rawGroups = body.getGroups();
        if (rawGroups instanceof List<?> list) {
            for (Object g : list) {
                List<Long> ids = Values.longList(g, "groups[]");
                if (!ids.isEmpty()) groups.add(ids);
            }
        } else if (rawGroups != null) {
            throw ApiException.badRequest("groups는 packetId 배열의 배열이어야 합니다.");
        }
        List<Long> current = Values.longList(body.getPacketIds(), "packetIds");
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
        List<PacketRefVO> refs = packets.requirePackets(user, flat, VIBRATION_TYPES, MAX_VIBRATION_PACKETS);
        Set<String> macs = PacketAccessService.macsOf(refs);
        Set<String> types = new HashSet<>();
        for (PacketRefVO r : refs) types.add(r.getSensorType());
        if (macs.size() > 1 || types.size() > 1) {
            throw ApiException.badRequest("한 번에는 같은 센서(MAC)·같은 종류의 패킷만 계산할 수 있습니다.");
        }
        Map<String, Object> req = new LinkedHashMap<>();
        if (!current.isEmpty()) req.put("packetIds", current);
        req.put("groups", groups);
        req.put("options", body.getOptions() instanceof Map<?, ?> ? body.getOptions() : Map.of());
        return req;
    }

    @Override
    public Map<String, Object> getUltrasonicDb() {
        Map<String, Object> stored = settings.getMap(KEY_ULTRASONIC_DB);
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            Map<String, Object> us = Values.asMap(dsp.defaults().get("ultrasonicDb"));
            if (us != null) out.putAll(us);
            out.put("computeAvailable", true);
        } catch (ApiException ex) {
            out.put("config", stored);
            out.put("computeAvailable", false);
        }
        out.put("saved", stored != null);
        return out;
    }

    @Override
    public OkResponse saveUltrasonicDb(AppUserPrincipal user, Map<String, Object> body, String ip) {
        Object value = body.containsKey("config") ? body.get("config") : body;
        Map<String, Object> checked = dsp.validate(KEY_ULTRASONIC_DB, value);
        Object clean = checked.get("value");
        if (Boolean.TRUE.equals(statsJob.status().get("rebuilding"))) {
            throw ApiException.conflict("STATS_REBUILDING", "통계를 다시 계산하는 중입니다. 끝난 뒤 저장하세요.");
        }
        settings.put(KEY_ULTRASONIC_DB, clean);
        boolean rebuildStarted = statsJob.triggerRebuildAsync("ultrasonic");

        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("config", clean);
        detail.put("ingestorReloaded", true);
        detail.put("statsRebuildStarted", rebuildStarted);
        audit.record(user.getId(), user.getUsername(), "ULTRASONIC_DB_UPDATE", "", detail, ip);
        return OkResponse.success().with("config", clean).with("formula", checked.get("formula"))
            .with("ingestorReloaded", true).with("statsRebuildStarted", rebuildStarted);
    }

    @Override
    public Map<String, Object> getMemsCorrection() {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            Map<String, Object> mems = Values.asMap(dsp.defaults().get("mems"));
            if (mems != null) out.putAll(mems);
            out.put("computeAvailable", true);
        } catch (ApiException ex) {
            Map<String, Object> active = dsp.activeStatProfile();
            out.put("correction", active == null ? null : active.get("correction"));
            out.put("g_per_lsb", active == null ? null : active.get("g_per_lsb"));
            out.put("computeAvailable", false);
        }
        return out;
    }

    @Override
    public OkResponse saveMemsCorrection(AppUserPrincipal user, MemsCorrectionRequest req, String ip) {
        Object corrIn = req.getCorrection();
        Object scaleIn = req.scale();
        if (corrIn == null && scaleIn == null) {
            throw ApiException.badRequest("correction 또는 gPerLsb 중 하나 이상이 필요합니다.");
        }
        Map<String, Object> active = dsp.activeStatProfile();
        Map<String, Object> current = active != null ? active : VibrationEngine.defaultStatProfileSettings(dsp.settings());
        Object corr = corrIn == null ? null : dsp.validate(KEY_MEMS_CORRECTION, corrIn).get("value");
        Map<String, Object> scale = scaleIn == null ? null
            : Values.asMap(dsp.validate(KEY_MEMS_SCALE, Map.of("g_per_lsb", scaleIn)).get("value"));

        // 공식 값은 활성 통계 기준 한 곳에만 둔다: 나머지 설정은 그대로 두고 MEMS 값만 바꾼 새 버전을 만든다.
        Map<String, Object> next = new LinkedHashMap<>(current);
        if (corr != null) next.put("correction", corr);
        if (scale != null) next.put("g_per_lsb", scale.get("g_per_lsb"));
        StatProfileRequest profile = new StatProfileRequest();
        profile.setSettings(next);
        profile.setNote("MEMS 보정 변경");
        Object rebuildStarted = stats.createProfile(user, profile, ip).extraFields().get("rebuildStarted");

        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("correction", corr);
        detail.put("scale", scale);
        detail.put("statsRebuildStarted", rebuildStarted);
        audit.record(user.getId(), user.getUsername(), "MEMS_CORRECTION_UPDATE", "", detail, ip);

        return OkResponse.success()
            .with("correction", next.get("correction"))
            .with("g_per_lsb", next.get("g_per_lsb"))
            .with("statsRebuildStarted", rebuildStarted);
    }
}
