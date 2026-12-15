package com.sensorplatform.controller;

import com.sensorplatform.error.ApiException;
import com.sensorplatform.mapper.SiteMapper;
import com.sensorplatform.security.AppUserPrincipal;
import com.sensorplatform.service.AccessControlService;
import com.sensorplatform.service.AuditService;
import com.sensorplatform.service.SiteService;
import com.sensorplatform.storage.FileStorage;
import com.sensorplatform.support.Values;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/** 현장 평면도·배치·통합 상태·상태 변화 알림 REST API (/api/site). */
@RestController
@RequestMapping("/api/site")
public class SiteController {

    private final SiteService siteService;
    private final SiteMapper siteMapper;
    private final AccessControlService access;
    private final AuditService audit;
    private final FileStorage storage;

    public SiteController(
            SiteService siteService,
            SiteMapper siteMapper,
            AccessControlService access,
            AuditService audit,
            FileStorage storage) {
        this.siteService = siteService;
        this.siteMapper = siteMapper;
        this.access = access;
        this.audit = audit;
        this.storage = storage;
    }

    @GetMapping("/plans")
    public Map<String, Object> listPlans(@AuthenticationPrincipal AppUserPrincipal user) {
        return siteService.listPlansAndPlacements(user);
    }

    @GetMapping("/status")
    public Map<String, Object> siteStatus(@AuthenticationPrincipal AppUserPrincipal user) {
        return siteService.buildStatus(user);
    }

    @GetMapping("/events")
    public Map<String, Object> siteEvents(
            @AuthenticationPrincipal AppUserPrincipal user,
            @RequestParam(defaultValue = "false") boolean includeAcked,
            @RequestParam(defaultValue = "100") int limit) {
        return Map.of("items", siteService.listEvents(user, includeAcked, limit));
    }

    public record AckReq(List<Long> ids, Boolean all, String note) {}

    @PostMapping("/events/ack")
    public Map<String, Object> ackEvents(
            @AuthenticationPrincipal AppUserPrincipal user,
            @RequestBody(required = false) AckReq body,
            HttpServletRequest req) {
        List<Long> ids = body == null ? null : body.ids();
        boolean all = body != null && Boolean.TRUE.equals(body.all());
        String note = body == null ? "" : body.note();
        int updated = siteService.ackEvents(user, ids, all, note);
        audit.record(user, "SITE_EVENT_ACK", "", Map.of("all", all, "updated", updated, "note", note == null ? "" : note), req);
        return Map.of("ok", true, "updated", updated);
    }

    @PostMapping(value = "/plans", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<Map<String, Object>> createPlan(
            @AuthenticationPrincipal AppUserPrincipal user,
            @RequestParam String name,
            @RequestParam(defaultValue = "1000") int width,
            @RequestParam(defaultValue = "700") int height,
            @RequestParam(defaultValue = "0") int sortOrder,
            @RequestParam("file") MultipartFile file,
            HttpServletRequest req) throws IOException {
        access.requireAdmin(user);
        String cleanName = name == null ? "" : name.trim();
        if (cleanName.isEmpty() || cleanName.length() > 100) throw ApiException.badRequest("평면도 이름은 1~100자여야 합니다.");
        if (width <= 0 || height <= 0) throw ApiException.badRequest("width와 height는 양수여야 합니다.");
        if (file == null || file.isEmpty()) throw ApiException.badRequest("평면도 이미지 파일이 필요합니다.");

        Map<String, Object> param = new HashMap<>();
        param.put("name", cleanName);
        param.put("width", width);
        param.put("height", height);
        param.put("sortOrder", sortOrder);
        siteMapper.insertFloorPlan(param);
        long planId = ((Number) param.get("id")).longValue();

        try {
            String stored = storage.saveFloorPlan(planId, file.getOriginalFilename(), file.getBytes());
            siteMapper.updateFloorPlanFile(planId, stored, null, null);
            audit.record(user, "FLOOR_PLAN_CREATE", "", Map.of("planId", planId, "name", cleanName, "file", stored), req);
            return ResponseEntity.status(HttpStatus.CREATED).body(Map.of(
                "id", planId, "name", cleanName, "file", stored,
                "width", width, "height", height, "sortOrder", sortOrder
            ));
        } catch (RuntimeException ex) {
            siteMapper.deleteFloorPlan(planId);
            throw ex;
        }
    }

    @GetMapping("/plans/{id}/image")
    public ResponseEntity<byte[]> servePlanImage(
            @AuthenticationPrincipal AppUserPrincipal user,
            @PathVariable long id) {
        access.requirePlanAccess(user, id);
        String file = siteMapper.findFloorPlanFile(id);
        if (file == null || file.isBlank()) {
            throw ApiException.notFound("평면도 이미지를 찾을 수 없습니다.");
        }
        FileStorage.StoredFile sf = storage.loadFloorPlan(file);
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.parseMediaType(sf.mediaType()));
        headers.set("X-Content-Type-Options", "nosniff");
        if ("image/svg+xml".equalsIgnoreCase(sf.mediaType())) {
            headers.set("Content-Security-Policy", "default-src 'none'; sandbox");
        }
        return new ResponseEntity<>(sf.bytes(), headers, HttpStatus.OK);
    }

    @PutMapping(value = "/plans/{id}/image", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public Map<String, Object> replacePlanImage(
            @AuthenticationPrincipal AppUserPrincipal user,
            @PathVariable long id,
            @RequestParam(required = false) Integer width,
            @RequestParam(required = false) Integer height,
            @RequestParam("file") MultipartFile file,
            HttpServletRequest req) throws IOException {
        access.requireAdmin(user);
        String prev = siteMapper.findFloorPlanFile(id);
        if (prev == null) throw ApiException.notFound("평면도를 찾을 수 없습니다.");
        if (file == null || file.isEmpty()) throw ApiException.badRequest("이미지 파일이 필요합니다.");

        String stored = storage.saveFloorPlan(id, file.getOriginalFilename(), file.getBytes());
        siteMapper.updateFloorPlanFile(id, stored, width, height);
        if (!prev.equals(stored)) {
            storage.deleteFloorPlan(prev);
        }
        audit.record(user, "FLOOR_PLAN_IMAGE_UPDATE", "", Map.of("planId", id, "file", stored), req);
        return Map.of("ok", true, "id", id, "file", stored);
    }

    public record PlanPatchReq(String name, Integer sortOrder) {}

    @PatchMapping("/plans/{id}")
    public Map<String, Object> patchPlan(
            @AuthenticationPrincipal AppUserPrincipal user,
            @PathVariable long id,
            @RequestBody PlanPatchReq body,
            HttpServletRequest req) {
        access.requireAdmin(user);
        if (siteMapper.countFloorPlanById(id) == 0) throw ApiException.notFound("평면도를 찾을 수 없습니다.");
        if (body.name() != null) {
            String n = body.name().trim();
            if (n.isEmpty() || n.length() > 100) throw ApiException.badRequest("평면도 이름은 1~100자여야 합니다.");
            siteMapper.updateFloorPlanName(id, n);
        }
        if (body.sortOrder() != null) {
            siteMapper.updateFloorPlanSortOrder(id, body.sortOrder());
        }
        audit.record(user, "FLOOR_PLAN_UPDATE", "", Map.of("planId", id), req);
        return Map.of("ok", true, "id", id);
    }

    @DeleteMapping("/plans/{id}")
    public Map<String, Object> deletePlan(
            @AuthenticationPrincipal AppUserPrincipal user,
            @PathVariable long id,
            HttpServletRequest req) {
        access.requireAdmin(user);
        String file = siteMapper.findFloorPlanFile(id);
        if (file == null) throw ApiException.notFound("평면도를 찾을 수 없습니다.");
        siteMapper.deleteFloorPlan(id);
        storage.deleteFloorPlan(file);
        audit.record(user, "FLOOR_PLAN_DELETE", "", Map.of("planId", id), req);
        return Map.of("ok", true);
    }

    public record PlacementItem(String mac, Long planId, Double x, Double y) {}
    public record PlacementsReq(List<PlacementItem> placements) {}

    @PutMapping("/placements")
    @Transactional
    public Map<String, Object> savePlacements(
            @AuthenticationPrincipal AppUserPrincipal user,
            @RequestBody PlacementsReq body,
            HttpServletRequest req) {
        access.requireAdmin(user);
        List<PlacementItem> items = body == null || body.placements() == null ? List.of() : body.placements();
        java.util.Set<String> seen = new java.util.HashSet<>();
        siteMapper.deleteAllPlacements();
        for (PlacementItem item : items) {
            if (item == null || item.planId() == null || item.x() == null || item.y() == null) {
                throw ApiException.badRequest("유효하지 않은 배치 항목입니다.");
            }
            String mac = Values.requireMac(item.mac());
            if (!seen.add(mac)) {
                throw ApiException.badRequest("센서 1대는 평면도 1곳에만 배치할 수 있습니다: " + mac);
            }
            if (item.x() < 0.0 || item.x() > 1.0 || item.y() < 0.0 || item.y() > 1.0) {
                throw ApiException.badRequest("좌표 x, y는 0~1 범위여야 합니다.");
            }
            siteMapper.insertPlacement(mac, item.planId(), item.x(), item.y());
        }
        audit.record(user, "PLACEMENTS_SAVE", "", Map.of("count", items.size()), req);
        return Map.of("ok", true, "count", items.size());
    }
}
