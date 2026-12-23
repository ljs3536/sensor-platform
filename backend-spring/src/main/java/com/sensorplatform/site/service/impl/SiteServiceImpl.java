package com.sensorplatform.site.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sensorplatform.common.client.InternalApiClient;
import com.sensorplatform.common.error.ApiException;
import com.sensorplatform.common.security.AppUserPrincipal;
import com.sensorplatform.common.storage.FileStorage;
import com.sensorplatform.common.support.Values;
import com.sensorplatform.site.dto.PlacementsRequest.PlacementItem;
import com.sensorplatform.site.dto.PlanCreateResponse;
import com.sensorplatform.site.dto.PlanListResponse;
import com.sensorplatform.site.dto.PlanPatchRequest;
import com.sensorplatform.site.dto.SiteStatusResponse;
import com.sensorplatform.site.dto.SiteStatusResponse.ReceiverBadge;
import com.sensorplatform.site.dto.SiteStatusResponse.SiteCounts;
import com.sensorplatform.site.dto.SiteStatusResponse.WatcherHealth;
import com.sensorplatform.site.mapper.SiteMapper;
import com.sensorplatform.site.service.SiteService;
import com.sensorplatform.site.vo.FloorPlanVO;
import com.sensorplatform.site.vo.SiteEventSearchVO;
import com.sensorplatform.site.vo.SiteEventVO;
import com.sensorplatform.site.vo.SiteSensorStatusVO;
import com.sensorplatform.site.vo.WorkerHeartbeatVO;
import com.sensorplatform.user.service.AccessControlService;
import com.sensorplatform.user.service.AdminScope;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.http.HttpMethod;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** {@link SiteService} 구현. */
@Service("siteService")
public class SiteServiceImpl implements SiteService {

    private final SiteMapper siteMapper;
    private final AccessControlService access;
    private final InternalApiClient internalClient;
    private final FileStorage storage;
    private final ObjectMapper mapper;

    public SiteServiceImpl(SiteMapper siteMapper, AccessControlService access, InternalApiClient internalClient,
                           FileStorage storage, ObjectMapper mapper) {
        this.siteMapper = siteMapper;
        this.access = access;
        this.internalClient = internalClient;
        this.storage = storage;
        this.mapper = mapper;
    }

    @Override
    public PlanListResponse listPlansAndPlacements(AppUserPrincipal user, boolean edit) {
        PlanListResponse out = new PlanListResponse();
        if (user.isAdmin()) {
            out.setPlans(siteMapper.selectAllPlans());
            out.setPlacements(siteMapper.selectAllPlacements());
            return out;
        }
        Set<String> allowed = access.allowedMacs(user);
        AdminScope scope = access.adminScope(user);
        List<FloorPlanVO> plans = siteMapper.selectVisiblePlans(scope.groupIds(), allowed, edit);
        if (edit) {
            for (FloorPlanVO p : plans) p.setEditable(p.getGroupId() != null && scope.contains(p.getGroupId()));
        }
        out.setPlans(plans);
        out.setPlacements(allowed.isEmpty() ? List.of() : siteMapper.selectPlacementsByMacs(allowed));
        return out;
    }

    @Override
    public SiteStatusResponse buildStatus(AppUserPrincipal user) {
        SiteStatusResponse out = new SiteStatusResponse();
        out.setReceiver(fetchReceiverBadge());
        Set<String> allowed = user.isAdmin() ? Set.of() : access.allowedMacs(user);
        WatcherHealth watcher = watcherHealth();
        if (!user.isAdmin() && allowed.isEmpty()) {
            SiteCounts empty = new SiteCounts();
            empty.setTotal(0);
            out.setSensors(List.of());
            out.setCounts(empty);
            out.setWatcherHealth(watcher);
            return out;
        }

        List<SiteSensorStatusVO> rows = siteMapper.selectSiteStatusSensors(user.isAdmin(), allowed);
        // JSON 컬럼을 객체로 풀고 상태(lost/ok/warn/alarm 등)별 건수를 집계한다.
        Map<String, Integer> byState = new LinkedHashMap<>();
        for (SiteSensorStatusVO r : rows) {
            r.setKindView(parseJson(r.getKindViewJson()));
            r.setMeta(parseJson(r.getMetaJson()));
            r.setConfigPayload(parseJson(r.getConfigPayloadJson()));
            r.setVibAiDetail(parseJson(r.getVibAiDetailJson()));
            if (r.getAiState() == null) r.setAiState("na");
            if (r.getState() == null) {
                // 등록 직후라 아직 감시 작업이 판정하지 않은 센서
                r.setState("lost");
                r.setLink("pending");
            } else if ("idle".equals(r.getState())) {
                r.setState("lost"); // 없어진 상태(확인 불가)로 저장된 행. 다음 감시 주기에 새 상태로 바뀐다
            } else if ("late".equals(r.getState())) {
                r.setState("ok");
            }
            byState.merge(r.getState(), 1, Integer::sum);
        }
        SiteCounts counts = new SiteCounts();
        counts.setTotal(rows.size());
        counts.setState(byState);
        out.setSensors(rows);
        out.setCounts(counts);
        out.setWatcherHealth(watcher);
        return out;
    }

    @Override
    public WatcherHealth watcherHealth() {
        WatcherHealth out = new WatcherHealth();
        WorkerHeartbeatVO row;
        try {
            row = siteMapper.selectWorkerHeartbeat("site_watch");
        } catch (RuntimeException ex) {
            row = null;
        }
        if (row == null) {
            out.setAlive(false);
            out.setStatus("unknown");
            out.setThresholdSeconds(WATCHER_STALE_MIN_S);
            return out;
        }
        long age = row.getAgeS() == null ? Long.MAX_VALUE : row.getAgeS();
        long interval = row.getIntervalS() == null ? 60L : row.getIntervalS();
        long threshold = Math.max(4L * interval, WATCHER_STALE_MIN_S);
        out.setAlive(age <= threshold);
        out.setStatus(row.getStatus() == null ? "unknown" : row.getStatus());
        out.setLastCheckedAt(Values.fmt(Values.toLdt(row.getBeatAt())));
        out.setStaleSeconds(age == Long.MAX_VALUE ? null : age);
        out.setIntervalSeconds(interval);
        out.setThresholdSeconds(threshold);
        return out;
    }

    @Override
    public List<SiteEventVO> listEvents(AppUserPrincipal user, boolean includeAcked, int limit, String mac) {
        int safeLimit = Math.max(1, Math.min(500, limit));
        Set<String> allowed = user.isAdmin() ? Set.of() : access.allowedMacs(user);
        if (!user.isAdmin() && allowed.isEmpty()) {
            return List.of();
        }
        String one = mac == null ? "" : mac.trim().toUpperCase();
        // 비관리자가 권한 밖의 MAC으로 필터링하면 빈 목록을 반환해 정보 노출을 막는다.
        if (!one.isEmpty() && !user.isAdmin() && !allowed.contains(one)) {
            return List.of();
        }
        SiteEventSearchVO search = new SiteEventSearchVO();
        search.setIsAdmin(user.isAdmin());
        search.setMacs(allowed);
        search.setIncludeAcked(includeAcked);
        search.setLimit(safeLimit);
        search.setMac(one.isEmpty() ? null : one);
        return siteMapper.selectSiteEvents(search);
    }

    @Override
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

    @Override
    public PlanCreateResponse createPlan(AppUserPrincipal user, Long groupId, String name, int width, int height,
                                         int sortOrder, String originalName, byte[] bytes) {
        String cleanName = name == null ? "" : name.trim();
        if (cleanName.isEmpty() || cleanName.length() > 100) throw ApiException.badRequest("평면도 이름은 1~100자여야 합니다.");
        if (width <= 0 || height <= 0) throw ApiException.badRequest("width와 height는 양수여야 합니다.");
        if (bytes == null) throw ApiException.badRequest("평면도 이미지 파일이 필요합니다.");
        requirePlanGroup(user, groupId);

        FloorPlanVO plan = new FloorPlanVO();
        plan.setGroupId(groupId);
        plan.setName(cleanName);
        plan.setWidth(width);
        plan.setHeight(height);
        plan.setSortOrder(sortOrder);
        siteMapper.insertFloorPlan(plan);
        long planId = plan.getId();
        try {
            String stored = storage.saveFloorPlan(planId, originalName, bytes);
            siteMapper.updateFloorPlanFile(planId, stored, null, null);
            PlanCreateResponse out = new PlanCreateResponse();
            out.setId(planId);
            out.setName(cleanName);
            out.setFile(stored);
            out.setWidth(width);
            out.setHeight(height);
            out.setSortOrder(sortOrder);
            return out;
        } catch (RuntimeException ex) {
            siteMapper.deleteFloorPlan(planId);
            throw ex;
        }
    }

    @Override
    public FileStorage.StoredFile loadPlanImage(long id) {
        String file = siteMapper.findFloorPlanFile(id);
        if (file == null || file.isBlank()) {
            throw ApiException.notFound("평면도 이미지를 찾을 수 없습니다.");
        }
        return storage.loadFloorPlan(file);
    }

    @Override
    public String replacePlanImage(long id, Integer width, Integer height, String originalName, byte[] bytes) {
        String prev = siteMapper.findFloorPlanFile(id);
        if (prev == null) throw ApiException.notFound("평면도를 찾을 수 없습니다.");
        if (bytes == null) throw ApiException.badRequest("이미지 파일이 필요합니다.");
        String stored = storage.saveFloorPlan(id, originalName, bytes);
        siteMapper.updateFloorPlanFile(id, stored, width, height);
        if (!prev.equals(stored)) {
            storage.deleteFloorPlan(prev);
        }
        return stored;
    }

    @Override
    public void patchPlan(AppUserPrincipal user, long id, PlanPatchRequest req) {
        if (siteMapper.countFloorPlanById(id) == 0) throw ApiException.notFound("평면도를 찾을 수 없습니다.");
        if (req.getGroupId() != null) {
            Long groupId = req.getGroupId() <= 0 ? null : req.getGroupId();
            requirePlanGroup(user, groupId);
            siteMapper.updateFloorPlanGroup(id, groupId);
        }
        if (req.getName() != null) {
            String n = req.getName().trim();
            if (n.isEmpty() || n.length() > 100) throw ApiException.badRequest("평면도 이름은 1~100자여야 합니다.");
            siteMapper.updateFloorPlanName(id, n);
        }
        if (req.getSortOrder() != null) {
            siteMapper.updateFloorPlanSortOrder(id, req.getSortOrder());
        }
    }

    @Override
    public void deletePlan(long id) {
        String file = siteMapper.findFloorPlanFile(id);
        if (file == null) throw ApiException.notFound("평면도를 찾을 수 없습니다.");
        siteMapper.deleteFloorPlan(id);
        storage.deleteFloorPlan(file);
    }

    @Override
    public void requirePlanEditable(AppUserPrincipal user, long id, boolean deleting) {
        FloorPlanVO plan = siteMapper.selectPlanById(id);
        if (plan == null) throw ApiException.notFound("평면도를 찾을 수 없습니다.");
        if (user.isAdmin()) return;
        if (plan.getGroupId() == null || !access.adminScope(user).contains(plan.getGroupId())) {
            throw ApiException.forbidden("FORBIDDEN_PLAN", "자기 그룹(하위 그룹 포함)의 평면도만 수정·삭제할 수 있습니다. 전사 평면도는 관리자만 바꿉니다.");
        }
        if (deleting && siteMapper.countPlacementsOutside(id, access.allowedMacs(user)) > 0) {
            throw ApiException.forbidden("FORBIDDEN_PLAN", "다른 그룹 센서가 배치된 평면도는 삭제할 수 없습니다.");
        }
    }

    /** 관리 그룹 지정 검사: NULL(전사)은 ADMIN만, 그룹은 존재해야 하고 ADMIN이 아니면 범위 안이어야 한다. */
    private void requirePlanGroup(AppUserPrincipal user, Long groupId) {
        AdminScope scope = access.adminScope(user);
        if (groupId == null) {
            if (!scope.all()) throw ApiException.badRequest("평면도를 관리할 그룹을 고르세요.");
            return;
        }
        if (!scope.contains(groupId)) {
            throw ApiException.forbidden("FORBIDDEN_SCOPE", "자신의 소속 그룹(하위 그룹 포함) 중에서 골라야 합니다.");
        }
        if (siteMapper.countGroupById(groupId) == 0) throw ApiException.badRequest("그룹을 찾을 수 없습니다.");
    }

    @Override
    @Transactional
    public int savePlacements(AppUserPrincipal user, List<PlacementItem> items) {
        List<PlacementItem> list = items == null ? new ArrayList<>() : items;
        Set<String> seen = new HashSet<>();
        if (user.isAdmin()) {
            siteMapper.deleteAllPlacements();
        } else {
            // 비관리자는 자기가 볼 수 있는 센서의 배치만, 배치 화면에 보이는 평면도에만 바꾼다.
            Set<String> allowed = access.allowedMacs(user);
            Set<Long> plans = new HashSet<>();
            for (FloorPlanVO p : siteMapper.selectVisiblePlans(access.adminScope(user).groupIds(), allowed, true)) {
                plans.add(p.getId());
            }
            for (PlacementItem item : list) {
                String mac = item == null ? "" : AccessControlService.normalizeMac(item.getMac());
                if (!allowed.contains(mac)) {
                    throw ApiException.forbidden("FORBIDDEN_MAC", "권한이 없는 센서는 배치할 수 없습니다: " + mac);
                }
                if (item.getPlanId() != null && !plans.contains(item.getPlanId())) {
                    throw ApiException.forbidden("FORBIDDEN_PLAN", "이 평면도에는 배치할 수 없습니다: " + item.getPlanId());
                }
            }
            if (!allowed.isEmpty()) siteMapper.deletePlacementsByMacs(allowed);
        }
        for (PlacementItem item : list) {
            if (item == null || item.getPlanId() == null || item.getX() == null || item.getY() == null) {
                throw ApiException.badRequest("유효하지 않은 배치 항목입니다.");
            }
            String mac = Values.requireMac(item.getMac());
            if (!seen.add(mac)) {
                throw ApiException.badRequest("센서 1대는 평면도 1곳에만 배치할 수 있습니다: " + mac);
            }
            if (item.getX() < 0.0 || item.getX() > 1.0 || item.getY() < 0.0 || item.getY() > 1.0) {
                throw ApiException.badRequest("좌표 x, y는 0~1 범위여야 합니다.");
            }
            siteMapper.insertPlacement(mac, item.getPlanId(), item.getX(), item.getY());
        }
        return list.size();
    }

    /** 수신기 {@code /health/ready}를 짧은 타임아웃(3초)으로 조회해 MQTT 수신기 상태 배지를 만든다. */
    private ReceiverBadge fetchReceiverBadge() {
        ReceiverBadge b = new ReceiverBadge();
        try {
            Map<String, Object> r = internalClient.callIngestor(HttpMethod.GET, "/health/ready", null, Duration.ofSeconds(3));
            b.setConnected(Boolean.TRUE.equals(r.get("mqtt_connected")));
            b.setActive(Boolean.TRUE.equals(r.get("mqtt_active")));
            b.setDbOk(Boolean.TRUE.equals(r.get("db_ok")));
        } catch (Exception ex) {
            b.setConnected(false);
            b.setActive(false);
            b.setDbOk(false);
        }
        return b;
    }

    /** JSON 컬럼 문자열 → 객체(빈 값·파싱 실패는 원문 그대로). */
    private Object parseJson(String s) {
        if (s == null || s.isBlank()) return s;
        try {
            return mapper.readValue(s, Object.class);
        } catch (Exception ignored) {
            return s;
        }
    }
}
