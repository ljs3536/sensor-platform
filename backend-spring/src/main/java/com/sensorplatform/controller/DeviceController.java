package com.sensorplatform.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sensorplatform.error.ApiException;
import com.sensorplatform.mapper.DeviceMapper;
import com.sensorplatform.security.AppUserPrincipal;
import com.sensorplatform.service.AccessControlService;
import com.sensorplatform.service.AuditService;
import com.sensorplatform.storage.FileStorage;
import com.sensorplatform.support.Values;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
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

    private final DeviceMapper deviceMapper;
    private final AccessControlService access;
    private final AuditService audit;
    private final FileStorage storage;
    private final ObjectMapper mapper;

    public DeviceController(
            DeviceMapper deviceMapper,
            AccessControlService access,
            AuditService audit,
            FileStorage storage,
            ObjectMapper mapper) {
        this.deviceMapper = deviceMapper;
        this.access = access;
        this.audit = audit;
        this.storage = storage;
        this.mapper = mapper;
    }

    /** 장치 목록을 이름 유무·센서종류·미배정 여부 및 사용자 MAC 권한 스코프에 따라 조회한다({@code unassigned=true}는 ADMIN 전용). */
    @GetMapping
    public Map<String, Object> listDevices(
            @AuthenticationPrincipal AppUserPrincipal user,
            @RequestParam(defaultValue = "false") boolean named,
            @RequestParam(required = false) String sensorType,
            @RequestParam(defaultValue = "false") boolean unassigned) {
        if (unassigned) {
            access.requireAdmin(user);
        }
        Set<String> allowed = user.isAdmin() ? Set.of() : access.allowedMacs(user);
        if (!user.isAdmin() && allowed.isEmpty()) {
            return Map.of("items", List.of());
        }

        String normType = (sensorType == null || sensorType.isBlank()) ? null : sensorType.trim().toUpperCase();
        List<Map<String, Object>> rows = deviceMapper.selectDevices(named, normType, unassigned, user.isAdmin(), allowed);
        for (Map<String, Object> r : rows) {
            parseJson(r, "kindView");
            parseJson(r, "meta");
        }
        return Map.of("items", rows);
    }

    /** 단일 MAC 장치의 상세 프로필·임계값·현장 상태·최근 설정·누적 패킷 수를 조회한다. */
    @GetMapping("/{mac}")
    public Map<String, Object> getDevice(
            @AuthenticationPrincipal AppUserPrincipal user,
            @PathVariable String mac) {
        String norm = AccessControlService.normalizeMac(mac);
        access.requireMacAccess(user, norm);
        Map<String, Object> found = deviceMapper.findDeviceDetail(norm);
        if (found == null) throw ApiException.notFound("장치를 찾을 수 없습니다: " + norm);
        Map<String, Object> row = new LinkedHashMap<>(found);
        parseJson(row, "kindView");
        parseJson(row, "meta");
        parseJson(row, "configPayload");
        row.put("packetCount", deviceMapper.countPacketsByMac(norm));
        return row;
    }

    /** 장치 프로필(표시 이름·설치 위치·확장 메타) 수정 요청 바디 레코드. */
    public record DevicePatchReq(String displayName, String location, Map<String, Object> meta) {}

    /** 장치 표시 이름·설치 위치·메타데이터를 수정한다(ADMIN 전용, 미등록 MAC은 자동 생성). */
    @PatchMapping("/{mac}")
    public Map<String, Object> patchDevice(
            @AuthenticationPrincipal AppUserPrincipal user,
            @PathVariable String mac,
            @RequestBody DevicePatchReq body,
            HttpServletRequest req) throws Exception {
        access.requireAdmin(user);
        String norm = Values.requireMac(mac);
        if (body.displayName() != null && body.displayName().trim().length() > 100) {
            throw ApiException.badRequest("표시 이름은 100자 이하여야 합니다.");
        }
        if (body.location() != null && body.location().trim().length() > 100) {
            throw ApiException.badRequest("설치 위치는 100자 이하여야 합니다.");
        }
        deviceMapper.ensureDevice(norm);
        if (body.displayName() != null) {
            deviceMapper.updateDisplayName(norm, body.displayName().trim());
        }
        if (body.location() != null) {
            deviceMapper.updateLocation(norm, body.location().trim());
        }
        if (body.meta() != null) {
            deviceMapper.updateMeta(norm, mapper.writeValueAsString(body.meta()));
        }
        audit.record(user, "DEVICE_UPDATE", norm, Map.of("displayName", body.displayName() == null ? "" : body.displayName()), req);
        return getDevice(user, norm);
    }

    /**
     * 장치 이름을 삭제한다(ADMIN 전용).
     * <p>
     * 수신된 원본 패킷이 0건이면 연관 배치·상태·임계값·그룹 매핑·사진까지 완전 삭제(purge)하고,
     * 패킷 이력이 있으면 데이터 보존을 위해 {@code display_name}만 비운다.
     */
    @DeleteMapping("/{mac}/name")
    @Transactional
    public Map<String, Object> deleteDeviceName(
            @AuthenticationPrincipal AppUserPrincipal user,
            @PathVariable String mac,
            HttpServletRequest req) {
        access.requireAdmin(user);
        String norm = AccessControlService.normalizeMac(mac);
        String photoFile = deviceMapper.findPhotoFile(norm);
        if (photoFile == null) throw ApiException.notFound("장치를 찾을 수 없습니다: " + norm);

        long pktCnt = deviceMapper.countPacketsByMac(norm);
        boolean purged = false;
        if (pktCnt == 0L) {
            deviceMapper.deletePlacementByMac(norm);
            deviceMapper.deleteSiteStateByMac(norm);
            deviceMapper.deleteSrssLimitByMac(norm);
            deviceMapper.deleteGroupDeviceByMac(norm);
            deviceMapper.deleteDevice(norm);
            storage.deleteSensorPhoto(photoFile);
            purged = true;
        } else {
            deviceMapper.updateDisplayName(norm, "");
        }
        audit.record(user, "DEVICE_NAME_DELETE", norm, Map.of("purged", purged), req);
        return Map.of("ok", true, "mac", norm, "purged", purged);
    }

    /** 대시보드/현황 표시 여부 변경 요청 바디 레코드. */
    public record VisibleReq(boolean visible) {}

    /** 장치의 대시보드·현황 표시 여부({@code visible})를 변경한다(ADMIN 전용). */
    @PatchMapping("/{mac}/visible")
    public Map<String, Object> patchVisible(
            @AuthenticationPrincipal AppUserPrincipal user,
            @PathVariable String mac,
            @RequestBody VisibleReq body,
            HttpServletRequest req) {
        access.requireAdmin(user);
        String norm = AccessControlService.normalizeMac(mac);
        int updated = deviceMapper.updateVisible(norm, body.visible());
        if (updated == 0) throw ApiException.notFound("장치를 찾을 수 없습니다: " + norm);
        audit.record(user, "DEVICE_VISIBLE", norm, Map.of("visible", body.visible()), req);
        return Map.of("ok", true, "mac", norm, "visible", body.visible());
    }

    /** 센서 종류별(ADXL/PIEZO/ULTRASONIC) 통계 노출 설정 요청 바디 레코드. */
    public record KindViewReq(Map<String, Object> kindView) {}

    /** 장치의 센서 종류별 통계 노출 설정({@code kind_view} JSON)을 변경한다(ADMIN 전용). */
    @PatchMapping("/{mac}/kind-view")
    public Map<String, Object> patchKindView(
            @AuthenticationPrincipal AppUserPrincipal user,
            @PathVariable String mac,
            @RequestBody KindViewReq body,
            HttpServletRequest req) throws Exception {
        access.requireAdmin(user);
        String norm = AccessControlService.normalizeMac(mac);
        String json = mapper.writeValueAsString(body.kindView() == null ? Map.of() : body.kindView());
        int updated = deviceMapper.updateKindView(norm, json);
        if (updated == 0) throw ApiException.notFound("장치를 찾을 수 없습니다: " + norm);
        audit.record(user, "DEVICE_KIND_VIEW", norm, Map.of("kindView", body.kindView() == null ? Map.of() : body.kindView()), req);
        return Map.of("ok", true, "mac", norm);
    }

    /** 진동 SRSS 임계값(위험·양호·주의) 설정 요청 바디 레코드. */
    public record SrssLimitReq(Double limitMmS, Double goodMmS, Double cautionMmS) {}

    /** 장치별 진동 SRSS 평가 구간({@code good < caution < limit})을 검증 후 UPSERT한다(ADMIN 전용). */
    @PutMapping("/{mac}/srss-limit")
    public Map<String, Object> putSrssLimit(
            @AuthenticationPrincipal AppUserPrincipal user,
            @PathVariable String mac,
            @RequestBody SrssLimitReq body,
            HttpServletRequest req) {
        access.requireAdmin(user);
        String norm = Values.requireMac(mac);
        if (body == null || body.limitMmS() == null || body.limitMmS() <= 0) {
            throw ApiException.badRequest("limitMmS는 0보다 커야 합니다.");
        }
        if (body.goodMmS() != null && body.goodMmS() <= 0) {
            throw ApiException.badRequest("goodMmS는 0보다 커야 합니다.");
        }
        if (body.cautionMmS() != null && body.cautionMmS() <= 0) {
            throw ApiException.badRequest("cautionMmS는 0보다 커야 합니다.");
        }
        if ((body.goodMmS() == null) != (body.cautionMmS() == null)) {
            throw ApiException.badRequest("goodMmS와 cautionMmS는 함께 입력하거나 함께 비워야 합니다.");
        }
        if (body.goodMmS() != null && !(body.goodMmS() < body.cautionMmS() && body.cautionMmS() < body.limitMmS())) {
            throw ApiException.badRequest("구간은 양호(goodMmS) < 주의(cautionMmS) < 위험(limitMmS) 순서여야 합니다.");
        }
        deviceMapper.upsertSrssLimit(norm, body.limitMmS(), body.goodMmS(), body.cautionMmS());
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("limitMmS", body.limitMmS());
        detail.put("goodMmS", body.goodMmS());
        detail.put("cautionMmS", body.cautionMmS());
        audit.record(user, "SRSS_LIMIT_UPDATE", norm, detail, req);
        return Map.of("ok", true, "mac", norm, "limitMmS", body.limitMmS());
    }

    /** 장치별 초음파 자동 AI 추론 활성화 및 적용 모델 변경 요청 바디 레코드. */
    public record ActiveModelReq(Boolean autoInferEnabled, Long activeModelId) {}

    /**
     * 장치의 자동 AI 추론 활성화 여부와 적용할 진단모델을 설정한다(운영자 이상 + 해당 MAC 권한 필요).
     * <p>
     * 공용 모델({@code mac='*'}) 또는 해당 MAC 전용이면서 {@code ready} 상태인 모델만 적용을 허용한다.
     */
    @PutMapping("/{mac}/active-model")
    public Map<String, Object> putActiveModel(
            @AuthenticationPrincipal AppUserPrincipal user,
            @PathVariable String mac,
            @RequestBody ActiveModelReq body,
            HttpServletRequest req) {
        access.requireOperatorOrAdmin(user);
        String norm = Values.requireMac(mac);
        access.requireMacAccess(user, norm);
        deviceMapper.ensureDevice(norm);

        Long modelId = body.activeModelId();
        if (modelId != null) {
            Map<String, Object> m = deviceMapper.findModelBasicById(modelId);
            if (m == null) throw ApiException.notFound("모델을 찾을 수 없습니다: " + modelId);
            String mMac = String.valueOf(m.get("mac"));
            String mStatus = String.valueOf(m.get("status"));
            if (!"*".equals(mMac) && !norm.equals(mMac)) {
                throw ApiException.badRequest("해당 센서에 적용할 수 없는 전용 모델입니다.");
            }
            if (!"ready".equals(mStatus)) {
                throw ApiException.badRequest("학습이 완료(ready)된 모델만 적용할 수 있습니다.");
            }
        }
        boolean enabled = body.autoInferEnabled() == null || body.autoInferEnabled();
        deviceMapper.updateActiveModel(norm, enabled, modelId);
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("autoInferEnabled", enabled);
        detail.put("activeModelId", modelId);
        audit.record(user, "DEVICE_ACTIVE_MODEL", norm, detail, req);
        return Map.of("ok", true, "mac", norm, "autoInferEnabled", enabled, "activeModelId", modelId == null ? 0 : modelId);
    }

    /** 장치에 등록된 설치 사진 바이너리를 권한 검증 후 반환한다({@code X-Content-Type-Options: nosniff}). */
    @GetMapping("/{mac}/photo")
    public ResponseEntity<byte[]> getPhoto(
            @AuthenticationPrincipal AppUserPrincipal user,
            @PathVariable String mac) {
        String norm = AccessControlService.normalizeMac(mac);
        access.requireMacAccess(user, norm);
        String file = deviceMapper.findPhotoFile(norm);
        if (file == null || file.isBlank()) {
            throw ApiException.notFound("센서 사진이 없습니다.");
        }
        FileStorage.StoredFile sf = storage.loadSensorPhoto(file);
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.parseMediaType(sf.mediaType()));
        headers.set("X-Content-Type-Options", "nosniff");
        return new ResponseEntity<>(sf.bytes(), headers, HttpStatus.OK);
    }

    /** 멀티파트로 업로드된 장치 설치 사진을 저장하고 기존 사진 파일이 다르면 정리한다(ADMIN 전용). */
    @PutMapping(value = "/{mac}/photo", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public Map<String, Object> uploadPhoto(
            @AuthenticationPrincipal AppUserPrincipal user,
            @PathVariable String mac,
            @RequestParam("file") MultipartFile file,
            HttpServletRequest req) throws IOException {
        access.requireAdmin(user);
        String norm = Values.requireMac(mac);
        if (file == null || file.isEmpty()) throw ApiException.badRequest("사진 파일이 필요합니다.");
        deviceMapper.ensureDevice(norm);
        String prev = deviceMapper.findPhotoFile(norm);
        String stored = storage.saveSensorPhoto(norm, file.getOriginalFilename(), file.getBytes());
        deviceMapper.updatePhotoFile(norm, stored);
        if (prev != null && !prev.equals(stored)) {
            storage.deleteSensorPhoto(prev);
        }
        audit.record(user, "DEVICE_PHOTO_UPLOAD", norm, Map.of("file", stored), req);
        return Map.of("ok", true, "mac", norm, "photoFile", stored);
    }

    /** 장치의 설치 사진 파일과 DB 참조({@code photo_file})를 삭제한다(ADMIN 전용). */
    @DeleteMapping("/{mac}/photo")
    public Map<String, Object> deletePhoto(
            @AuthenticationPrincipal AppUserPrincipal user,
            @PathVariable String mac,
            HttpServletRequest req) {
        access.requireAdmin(user);
        String norm = AccessControlService.normalizeMac(mac);
        String prev = deviceMapper.findPhotoFile(norm);
        if (prev == null) throw ApiException.notFound("장치를 찾을 수 없습니다: " + norm);
        deviceMapper.updatePhotoFile(norm, "");
        storage.deleteSensorPhoto(prev);
        audit.record(user, "DEVICE_PHOTO_DELETE", norm, Map.of(), req);
        return Map.of("ok", true, "mac", norm);
    }

    /** 결과 행의 JSON 문자열 필드를 객체로 역직렬화한다. */
    private void parseJson(Map<String, Object> row, String key) {
        Object v = row.get(key);
        if (v instanceof String s && !s.isBlank()) {
            try {
                row.put(key, mapper.readValue(s, Object.class));
            } catch (Exception ignored) {
            }
        }
    }
}
