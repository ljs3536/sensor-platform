package com.sensorplatform.device.controller;

import com.sensorplatform.common.dto.ItemsResponse;
import com.sensorplatform.common.dto.OkResponse;
import com.sensorplatform.common.error.ApiException;
import com.sensorplatform.common.security.AppUserPrincipal;
import com.sensorplatform.common.storage.FileStorage;
import com.sensorplatform.common.support.Values;
import com.sensorplatform.device.dto.DeviceUpdateRequest;
import com.sensorplatform.device.dto.ModelAssignRequest;
import com.sensorplatform.device.dto.SrssLimitRequest;
import com.sensorplatform.device.service.DeviceService;
import com.sensorplatform.device.vo.DeviceDetailVO;
import com.sensorplatform.device.vo.DeviceSearchVO;
import com.sensorplatform.device.vo.DeviceVO;
import com.sensorplatform.device.vo.VibActiveModelVO;
import com.sensorplatform.system.service.AuditService;
import com.sensorplatform.user.service.AccessControlService;
import com.sensorplatform.user.service.GroupAdminService;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/** 장치 프로필·표시 설정·진동 평가 구간·자동 추론 모델·사진 API (/api/devices). */
@RestController
@RequestMapping("/api/devices")
public class DeviceController {

    private final DeviceService deviceService;
    private final AccessControlService access;
    private final AuditService audit;
    private final GroupAdminService groupAdminService;

    public DeviceController(DeviceService deviceService, AccessControlService access, AuditService audit,
                            GroupAdminService groupAdminService) {
        this.deviceService = deviceService;
        this.access = access;
        this.audit = audit;
        this.groupAdminService = groupAdminService;
    }

    /** 장치 관리 화면 + 조작 기능 허용(센서 등록·정보 수정·평가 구간) */
    private void requireDeviceOperate(AppUserPrincipal user) {
        access.requirePage(user, "settings.devices");
        access.requireOperatorOrAdmin(user);
    }

    /** 센서 정보 수정 권한 + 그 센서를 볼 수 있는지 */
    private void requireDeviceEdit(AppUserPrincipal user, String mac) {
        requireDeviceOperate(user);
        access.requireMacAccess(user, mac);
    }

    /**
     * 장치 목록(이름 유무·센서 종류·미배정 필터, 사용자 MAC 권한 범위).
     * {@code unassigned=true}는 어느 그룹에도 없는 센서(등록 대상)로, 장치 관리 + 조작 기능 허용이 필요하다.
     */
    @GetMapping
    public ItemsResponse<DeviceVO> listDevices(
            @AuthenticationPrincipal AppUserPrincipal user,
            @RequestParam(defaultValue = "false") boolean named,
            @RequestParam(required = false) String sensorType,
            @RequestParam(defaultValue = "false") boolean unassigned) {
        if (unassigned) {
            requireDeviceOperate(user);
            DeviceSearchVO search = new DeviceSearchVO();
            search.setNamed(named);
            search.setSensorType(sensorType == null || sensorType.isBlank() ? null : sensorType.trim().toUpperCase());
            search.setUnassigned(true);
            search.setIsAdmin(true); // 미배정 센서는 어느 부서 것도 아니므로 MAC 범위로 거르지 않는다
            search.setMacs(Set.of());
            return ItemsResponse.of(deviceService.listDevices(search));
        }
        Set<String> allowed = user.isAdmin() ? Set.of() : access.allowedMacs(user);
        if (!user.isAdmin() && allowed.isEmpty()) {
            return ItemsResponse.of(new ArrayList<>());
        }
        DeviceSearchVO search = new DeviceSearchVO();
        search.setNamed(named);
        search.setSensorType(sensorType == null || sensorType.isBlank() ? null : sensorType.trim().toUpperCase());
        search.setUnassigned(unassigned);
        search.setIsAdmin(user.isAdmin());
        search.setMacs(allowed);
        return ItemsResponse.of(deviceService.listDevices(search));
    }

    /** 장치 상세(프로필·구간·모델 지정·최근 설정·누적 패킷 수). */
    @GetMapping("/{mac}")
    public DeviceDetailVO getDevice(@AuthenticationPrincipal AppUserPrincipal user, @PathVariable String mac) {
        String norm = AccessControlService.normalizeMac(mac);
        access.requireMacAccess(user, norm);
        return deviceService.getDevice(norm);
    }

    /**
     * 장치 표시 이름·설치 위치·메타데이터 수정(장치 관리 + 조작 기능 허용, 없는 MAC은 등록).
     * ADMIN이 아니면 볼 수 있는 센서만 고치고, 어느 그룹에도 없는 센서는 범위 안 그룹({@code groupId})에 넣으며 등록한다.
     */
    @PatchMapping("/{mac}")
    public DeviceDetailVO patchDevice(@AuthenticationPrincipal AppUserPrincipal user, @PathVariable String mac,
                                      @RequestBody DeviceUpdateRequest body, HttpServletRequest req) {
        requireDeviceOperate(user);
        String norm = Values.requireMac(mac);
        groupAdminService.claimDevice(user, norm, body.getGroupId());
        deviceService.patchDevice(norm, body);
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("displayName", body.getDisplayName() == null ? "" : body.getDisplayName());
        if (body.getGroupId() != null) detail.put("groupId", body.getGroupId());
        audit.record(user, "DEVICE_UPDATE", norm, detail, req);
        return getDevice(user, norm);
    }

    /**
     * 장치 이름 삭제(장치 관리 + 조작 기능 허용). 패킷이 없으면 배치·상태·구간·그룹·사진까지 완전히 지우고,
     * 있으면 데이터 보존을 위해 표시 이름만 비운다.
     */
    @DeleteMapping("/{mac}/name")
    public OkResponse deleteDeviceName(@AuthenticationPrincipal AppUserPrincipal user, @PathVariable String mac,
                                                     HttpServletRequest req) {
        String norm = AccessControlService.normalizeMac(mac);
        requireDeviceEdit(user, norm);
        boolean purged = deviceService.deleteDeviceName(norm);
        audit.record(user, "DEVICE_NAME_DELETE", norm, Map.of("purged", purged), req);
        return OkResponse.success().with("mac", norm).with("purged", purged);
    }

    /** 현황·통계 표시 여부(장치 관리 + 조작 기능 허용). */
    @PatchMapping("/{mac}/visible")
    public OkResponse patchVisible(@AuthenticationPrincipal AppUserPrincipal user, @PathVariable String mac,
                                        @RequestBody DeviceUpdateRequest body, HttpServletRequest req) {
        String norm = AccessControlService.normalizeMac(mac);
        requireDeviceEdit(user, norm);
        boolean visible = Boolean.TRUE.equals(body.getVisible());
        deviceService.setVisible(norm, visible);
        audit.record(user, "DEVICE_VISIBLE", norm, Map.of("visible", visible), req);
        return OkResponse.success().with("mac", norm).with("visible", visible);
    }

    /** 센서 종류별 표시 설정(장치 관리 + 조작 기능 허용). */
    @PatchMapping("/{mac}/kind-view")
    public OkResponse patchKindView(@AuthenticationPrincipal AppUserPrincipal user, @PathVariable String mac,
                                     @RequestBody DeviceUpdateRequest body, HttpServletRequest req) {
        String norm = AccessControlService.normalizeMac(mac);
        requireDeviceEdit(user, norm);
        Map<String, Object> kindView = body.getKindView() == null ? Map.of() : body.getKindView();
        deviceService.setKindView(norm, kindView);
        audit.record(user, "DEVICE_KIND_VIEW", norm, Map.of("kindView", kindView), req);
        return OkResponse.success().with("mac", norm);
    }

    /** 진동 SRSS 평가 구간({@code good < caution < limit}) 저장(장치 관리 + 조작 기능 허용). */
    @PutMapping("/{mac}/srss-limit")
    public OkResponse putSrssLimit(@AuthenticationPrincipal AppUserPrincipal user, @PathVariable String mac,
                                          @RequestBody SrssLimitRequest body, HttpServletRequest req) {
        String norm = Values.requireMac(mac);
        requireDeviceEdit(user, norm);
        deviceService.saveSrssLimit(norm, body);
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("limitMmS", body.getLimitMmS());
        detail.put("goodMmS", body.getGoodMmS());
        detail.put("cautionMmS", body.getCautionMmS());
        audit.record(user, "SRSS_LIMIT_UPDATE", norm, detail, req);
        return OkResponse.success().with("mac", norm).with("limitMmS", body.getLimitMmS());
    }

    /** 초음파 자동 추론 여부와 적용 모델(운영자 이상 + MAC 권한). 공용 또는 이 MAC 전용 ready 모델만. */
    @PutMapping("/{mac}/active-model")
    public OkResponse putActiveModel(@AuthenticationPrincipal AppUserPrincipal user, @PathVariable String mac,
                                              @RequestBody ModelAssignRequest body, HttpServletRequest req) {
        access.requireOperatorOrAdmin(user);
        String norm = Values.requireMac(mac);
        access.requireMacAccess(user, norm);
        boolean enabled = deviceService.saveActiveModel(norm, body);
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("autoInferEnabled", enabled);
        detail.put("activeModelId", body.getModelId());
        audit.record(user, "DEVICE_ACTIVE_MODEL", norm, detail, req);
        return OkResponse.success().with("mac", norm).with("autoInferEnabled", enabled).with("activeModelId", body.getModelId() == null ? 0L : body.getModelId());
    }

    /** 센서 종류(PIEZO/ADXL)별 진동 모델 지정 목록. */
    @GetMapping("/{mac}/vib-models")
    public ItemsResponse<VibActiveModelVO> getVibModels(@AuthenticationPrincipal AppUserPrincipal user, @PathVariable String mac) {
        String norm = Values.requireMac(mac);
        access.requireMacAccess(user, norm);
        return ItemsResponse.of(deviceService.vibActiveModels(norm)).with("mac", norm);
    }

    /** PIEZO 또는 ADXL 진동 모델과 자동 추론 스위치 지정·해제(운영자 이상 + MAC 권한). */
    @PutMapping("/{mac}/vib-model")
    public OkResponse putVibModel(@AuthenticationPrincipal AppUserPrincipal user, @PathVariable String mac,
                                            @RequestBody ModelAssignRequest body, HttpServletRequest req) {
        access.requireOperatorOrAdmin(user);
        String norm = Values.requireMac(mac);
        access.requireMacAccess(user, norm);
        String type = deviceService.saveVibModel(norm, body);
        Long modelId = body.getModelId() == null || body.getModelId() <= 0 ? null : body.getModelId();
        boolean enabled = body.getAutoInferEnabled() == null || body.getAutoInferEnabled();
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("sensorType", type);
        detail.put("modelId", modelId);
        detail.put("autoInferEnabled", enabled);
        audit.record(user, "DEVICE_VIB_MODEL", norm, detail, req);
        return OkResponse.success().with("mac", norm).with("sensorType", type).with("modelId", modelId == null ? 0L : modelId).with("autoInferEnabled", enabled);
    }

    /** 설치 사진 바이너리(권한 검증, {@code X-Content-Type-Options: nosniff}). */
    @GetMapping("/{mac}/photo")
    public ResponseEntity<byte[]> getPhoto(@AuthenticationPrincipal AppUserPrincipal user, @PathVariable String mac) {
        String norm = AccessControlService.normalizeMac(mac);
        access.requireMacAccess(user, norm);
        FileStorage.StoredFile sf = deviceService.loadPhoto(norm);
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.parseMediaType(sf.mediaType()));
        headers.set("X-Content-Type-Options", "nosniff");
        return new ResponseEntity<>(sf.bytes(), headers, HttpStatus.OK);
    }

    /** 설치 사진 업로드(장치 관리 + 조작 기능 허용, 멀티파트). */
    @PutMapping(value = "/{mac}/photo", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public OkResponse uploadPhoto(@AuthenticationPrincipal AppUserPrincipal user, @PathVariable String mac,
                                           @RequestParam("file") MultipartFile file, HttpServletRequest req) throws IOException {
        String norm = Values.requireMac(mac);
        requireDeviceEdit(user, norm);
        if (file == null || file.isEmpty()) throw ApiException.badRequest("사진 파일이 필요합니다.");
        String stored = deviceService.savePhoto(norm, file.getOriginalFilename(), file.getBytes());
        audit.record(user, "DEVICE_PHOTO_UPLOAD", norm, Map.of("file", stored), req);
        return OkResponse.success().with("mac", norm).with("photoFile", stored);
    }

    /** 설치 사진 파일과 DB 참조 삭제(장치 관리 + 조작 기능 허용). */
    @DeleteMapping("/{mac}/photo")
    public OkResponse deletePhoto(@AuthenticationPrincipal AppUserPrincipal user, @PathVariable String mac,
                                   HttpServletRequest req) {
        String norm = AccessControlService.normalizeMac(mac);
        requireDeviceEdit(user, norm);
        deviceService.deletePhoto(norm);
        audit.record(user, "DEVICE_PHOTO_DELETE", norm, Map.of(), req);
        return OkResponse.success().with("mac", norm);
    }
}
