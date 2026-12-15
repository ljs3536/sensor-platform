package com.sensorplatform.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sensorplatform.client.InternalApiClient;
import com.sensorplatform.error.ApiException;
import com.sensorplatform.mapper.SiteMapper;
import com.sensorplatform.security.AppUserPrincipal;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.http.HttpMethod;
import org.springframework.stereotype.Service;

@Service
public class SiteService {

    private final SiteMapper siteMapper;
    private final AccessControlService access;
    private final InternalApiClient internalClient;
    private final ObjectMapper mapper;

    public SiteService(
            SiteMapper siteMapper,
            AccessControlService access,
            InternalApiClient internalClient,
            ObjectMapper mapper) {
        this.siteMapper = siteMapper;
        this.access = access;
        this.internalClient = internalClient;
        this.mapper = mapper;
    }

    public Map<String, Object> listPlansAndPlacements(AppUserPrincipal user) {
        if (user.isAdmin()) {
            return Map.of(
                "plans", siteMapper.selectAllPlans(),
                "placements", siteMapper.selectAllPlacements()
            );
        }
        Set<String> allowed = access.allowedMacs(user);
        if (allowed.isEmpty()) {
            return Map.of("plans", List.of(), "placements", List.of());
        }
        return Map.of(
            "plans", siteMapper.selectPlansByMacs(allowed),
            "placements", siteMapper.selectPlacementsByMacs(allowed)
        );
    }

    public Map<String, Object> buildStatus(AppUserPrincipal user) {
        Map<String, Object> receiver = fetchReceiverBadge();
        Set<String> allowed = user.isAdmin() ? Set.of() : access.allowedMacs(user);
        if (!user.isAdmin() && allowed.isEmpty()) {
            return Map.of("receiver", receiver, "sensors", List.of(), "counts", Map.of("total", 0));
        }

        List<Map<String, Object>> rows = siteMapper.selectSiteStatusSensors(user.isAdmin(), allowed);
        Map<String, Integer> byState = new LinkedHashMap<>();
        for (Map<String, Object> r : rows) {
            parseJsonField(r, "kindView");
            parseJsonField(r, "meta");
            parseJsonField(r, "configPayload");
            String st = r.get("state") == null ? "idle" : String.valueOf(r.get("state"));
            r.put("state", st);
            byState.merge(st, 1, Integer::sum);
        }
        Map<String, Object> counts = new LinkedHashMap<>();
        counts.put("total", rows.size());
        counts.put("state", byState);

        return Map.of("receiver", receiver, "sensors", rows, "counts", counts);
    }

    public List<Map<String, Object>> listEvents(AppUserPrincipal user, boolean includeAcked, int limit) {
        int safeLimit = Math.max(1, Math.min(500, limit));
        Set<String> allowed = user.isAdmin() ? Set.of() : access.allowedMacs(user);
        if (!user.isAdmin() && allowed.isEmpty()) {
            return List.of();
        }
        return siteMapper.selectSiteEvents(user.isAdmin(), allowed, includeAcked, safeLimit);
    }

    public int ackEvents(AppUserPrincipal user, List<Long> ids, boolean all, String note) {
        access.requireOperatorOrAdmin(user);
        String cleanNote = note == null ? "" : note.trim();
        if (cleanNote.length() > 300) cleanNote = cleanNote.substring(0, 300);

        Set<String> allowed = user.isAdmin() ? Set.of() : access.allowedMacs(user);
        if (!user.isAdmin() && allowed.isEmpty()) {
            return 0;
        }
        if (!all && (ids == null || ids.isEmpty())) {
            throw ApiException.badRequest("확인할 알림 ids 또는 all=true가 필요합니다.");
        }
        return siteMapper.ackSiteEvents(user.getId(), cleanNote, user.isAdmin(), allowed, all, ids);
    }

    private Map<String, Object> fetchReceiverBadge() {
        try {
            Map<String, Object> r = internalClient.callIngestor(HttpMethod.GET, "/health/ready", null, Duration.ofSeconds(3));
            return Map.of(
                "connected", Boolean.TRUE.equals(r.get("mqtt_connected")),
                "active", Boolean.TRUE.equals(r.get("mqtt_active")),
                "dbOk", Boolean.TRUE.equals(r.get("db_ok"))
            );
        } catch (Exception ex) {
            return Map.of("connected", false, "active", false, "dbOk", false);
        }
    }

    private void parseJsonField(Map<String, Object> row, String key) {
        Object v = row.get(key);
        if (v instanceof String s && !s.isBlank()) {
            try {
                row.put(key, mapper.readValue(s, Object.class));
            } catch (Exception ignored) {
            }
        }
    }
}
