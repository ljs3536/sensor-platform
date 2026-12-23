package com.sensorplatform.site.controller;

import com.sensorplatform.common.dto.IdResponse;
import com.sensorplatform.common.dto.ItemsResponse;
import com.sensorplatform.common.dto.OkResponse;
import com.sensorplatform.common.security.AppUserPrincipal;
import com.sensorplatform.common.storage.FileStorage;
import com.sensorplatform.site.dto.EventAckRequest;
import com.sensorplatform.site.dto.PlacementsRequest;
import com.sensorplatform.site.dto.PlanCreateResponse;
import com.sensorplatform.site.dto.PlanListResponse;
import com.sensorplatform.site.dto.PlanPatchRequest;
import com.sensorplatform.site.dto.SiteStatusResponse;
import com.sensorplatform.site.service.SiteService;
import com.sensorplatform.site.vo.SiteEventVO;
import com.sensorplatform.system.service.AuditService;
import com.sensorplatform.user.service.AccessControlService;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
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
    private final AccessControlService access;
    private final AuditService audit;

    public SiteController(SiteService siteService, AccessControlService access, AuditService audit) {
        this.siteService = siteService;
        this.access = access;
        this.audit = audit;
    }

    /**
     * 사용자가 열람 가능한 평면도 목록과 센서 배치 좌표를 조회한다.
     * {@code edit=true}는 평면도 배치 화면용(평면도 배치 권한 필요): 평면도는 전부, 배치는 볼 수 있는 센서만.
     */
    @GetMapping("/plans")
    public PlanListResponse listPlans(@AuthenticationPrincipal AppUserPrincipal user,
                                      @RequestParam(defaultValue = "false") boolean edit) {
        if (edit) access.requirePage(user, "admin.plan");
        return siteService.listPlansAndPlacements(user, edit);
    }

    /** 현장 현황 화면의 수신기 연결 배지, 센서별 실시간 상태, 상태별 카운트를 조회한다. */
    @GetMapping("/status")
    public SiteStatusResponse siteStatus(@AuthenticationPrincipal AppUserPrincipal user) {
        return siteService.buildStatus(user);
    }

    /** 현장 알림 이벤트 목록을 권한 스코프 내에서 조회한다({@code mac} 지정 시 해당 센서 이력). */
    @GetMapping("/events")
    public ItemsResponse<SiteEventVO> siteEvents(
            @AuthenticationPrincipal AppUserPrincipal user,
            @RequestParam(defaultValue = "false") boolean includeAcked,
            @RequestParam(defaultValue = "100") int limit,
            @RequestParam(defaultValue = "") String mac) {
        // mac: 플로팅 센서 카드의 개별 센서 최근 상태 이력(레거시 card-history)
        return ItemsResponse.of(siteService.listEvents(user, includeAcked, limit, mac));
    }

    /** 선택 또는 전체 미확인 현장 알림을 확인(ack) 처리하고 감사 로그를 남긴다(운영자 이상). */
    @PostMapping("/events/ack")
    public OkResponse ackEvents(
            @AuthenticationPrincipal AppUserPrincipal user,
            @RequestBody(required = false) EventAckRequest body,
            HttpServletRequest req) {
        List<Long> ids = body == null ? null : body.getIds();
        boolean all = body != null && Boolean.TRUE.equals(body.getAll());
        String note = body == null ? "" : body.getNote();
        int updated = siteService.ackEvents(user, ids, all, note);
        audit.record(user, "SITE_EVENT_ACK", "", Map.of("all", all, "updated", updated, "note", note == null ? "" : note), req);
        return OkResponse.success().with("updated", updated);
    }

    /**
     * 멀티파트 이미지 업로드로 새 평면도를 등록한다(평면도 배치 권한).
     *
     * DB 행을 먼저 삽입해 ID를 발급받은 뒤 파일을 저장하며, 파일 검증·저장 실패 시 DB 행을 보상 삭제한다.
     */
    @PostMapping(value = "/plans", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<PlanCreateResponse> createPlan(
            @AuthenticationPrincipal AppUserPrincipal user,
            @RequestParam String name,
            @RequestParam(defaultValue = "1000") int width,
            @RequestParam(defaultValue = "700") int height,
            @RequestParam(defaultValue = "0") int sortOrder,
            @RequestParam(required = false) Long groupId,
            @RequestParam("file") MultipartFile file,
            HttpServletRequest req) throws IOException {
        access.requirePage(user, "admin.plan");
        PlanCreateResponse out = siteService.createPlan(user, groupId, name, width, height, sortOrder,
            file == null ? null : file.getOriginalFilename(), bytesOrNull(file));
        audit.record(user, "FLOOR_PLAN_CREATE", "",
            Map.of("planId", out.getId(), "name", out.getName(), "file", out.getFile(), "groupId", groupId == null ? 0L : groupId), req);
        return ResponseEntity.status(HttpStatus.CREATED).body(out);
    }

    /**
     * 평면도 이미지 바이너리를 접근 권한 검증 후 반환한다.
     *
     * SVG 업로드 시 XSS 스크립트 실행을 막기 위해 {@code Content-Security-Policy: default-src 'none'; sandbox}를 강제한다.
     */
    @GetMapping("/plans/{id}/image")
    public ResponseEntity<byte[]> servePlanImage(
            @AuthenticationPrincipal AppUserPrincipal user,
            @PathVariable long id) {
        access.requirePlanAccess(user, id);
        FileStorage.StoredFile sf = siteService.loadPlanImage(id);
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.parseMediaType(sf.mediaType()));
        headers.set("X-Content-Type-Options", "nosniff");
        if ("image/svg+xml".equalsIgnoreCase(sf.mediaType())) {
            headers.set("Content-Security-Policy", "default-src 'none'; sandbox");
        }
        return new ResponseEntity<>(sf.bytes(), headers, HttpStatus.OK);
    }

    /** 기존 평면도의 이미지 파일과 해상도(width/height)를 교체한다(평면도 배치 권한, 이전 확장자 파일 정리). */
    @PutMapping(value = "/plans/{id}/image", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public OkResponse replacePlanImage(
            @AuthenticationPrincipal AppUserPrincipal user,
            @PathVariable long id,
            @RequestParam(required = false) Integer width,
            @RequestParam(required = false) Integer height,
            @RequestParam("file") MultipartFile file,
            HttpServletRequest req) throws IOException {
        access.requirePage(user, "admin.plan");
        siteService.requirePlanEditable(user, id, false);
        String stored = siteService.replacePlanImage(id, width, height,
            file == null ? null : file.getOriginalFilename(), bytesOrNull(file));
        audit.record(user, "FLOOR_PLAN_IMAGE_UPDATE", "", Map.of("planId", id, "file", stored), req);
        return OkResponse.success().with("id", id).with("file", stored);
    }

    /** 평면도 이름·정렬 순서·관리 그룹을 수정한다(평면도 배치 권한, ADMIN이 아니면 자기 그룹 평면도만). */
    @PatchMapping("/plans/{id}")
    public IdResponse patchPlan(
            @AuthenticationPrincipal AppUserPrincipal user,
            @PathVariable long id,
            @RequestBody PlanPatchRequest body,
            HttpServletRequest req) {
        access.requirePage(user, "admin.plan");
        siteService.requirePlanEditable(user, id, false);
        siteService.patchPlan(user, id, body);
        audit.record(user, "FLOOR_PLAN_UPDATE", "", Map.of("planId", id), req);
        return new IdResponse(id);
    }

    /** 평면도 메타데이터와 로컬 스토리지 이미지 파일을 삭제한다(평면도 배치 권한). */
    @DeleteMapping("/plans/{id}")
    public OkResponse deletePlan(
            @AuthenticationPrincipal AppUserPrincipal user,
            @PathVariable long id,
            HttpServletRequest req) {
        access.requirePage(user, "admin.plan");
        siteService.requirePlanEditable(user, id, true);
        siteService.deletePlan(id);
        audit.record(user, "FLOOR_PLAN_DELETE", "", Map.of("planId", id), req);
        return OkResponse.success();
    }

    /** 센서 배치 좌표를 중복·범위(0~1) 검증 후 트랜잭션으로 일괄 교체한다(평면도 배치 권한, 비관리자는 볼 수 있는 센서만). */
    @PutMapping("/placements")
    public OkResponse savePlacements(
            @AuthenticationPrincipal AppUserPrincipal user,
            @RequestBody PlacementsRequest body,
            HttpServletRequest req) {
        access.requirePage(user, "admin.plan");
        int count = siteService.savePlacements(user, body == null ? null : body.getPlacements());
        audit.record(user, "PLACEMENTS_SAVE", "", Map.of("count", count), req);
        return OkResponse.success().with("count", count);
    }

    /** 비어 있지 않은 업로드 파일의 바이트(없거나 비면 {@code null}). */
    private static byte[] bytesOrNull(MultipartFile file) throws IOException {
        return file == null || file.isEmpty() ? null : file.getBytes();
    }
}
