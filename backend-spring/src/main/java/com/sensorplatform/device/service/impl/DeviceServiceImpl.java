package com.sensorplatform.device.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sensorplatform.common.error.ApiException;
import com.sensorplatform.common.storage.FileStorage;
import com.sensorplatform.common.support.Values;
import com.sensorplatform.device.dto.DeviceUpdateRequest;
import com.sensorplatform.device.event.DeviceNameChangedEvent;
import com.sensorplatform.device.dto.ModelAssignRequest;
import com.sensorplatform.device.dto.SrssLimitRequest;
import com.sensorplatform.device.mapper.DeviceMapper;
import com.sensorplatform.device.service.DeviceService;
import com.sensorplatform.device.vo.DeviceDetailVO;
import com.sensorplatform.device.vo.DeviceSearchVO;
import com.sensorplatform.device.vo.DeviceVO;
import com.sensorplatform.device.vo.VibActiveModelVO;
import com.sensorplatform.model.vo.AiModelVO;
import com.sensorplatform.site.event.SiteRecheckRequested;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionalEventListener;

/** {@link DeviceService} 구현. */
@Service("deviceService")
public class DeviceServiceImpl implements DeviceService {

    private final DeviceMapper deviceMapper;
    private final FileStorage storage;
    private final ObjectMapper mapper;
    private final ApplicationEventPublisher events;

    /** 표시 이름 캐시 유지 시간. 이 서비스 밖(DB 직접 수정)에서 바꾼 이름도 이 시간 안에 반영된다. */
    private static final long NAMES_TTL_MS = 10_000;
    private volatile Map<String, String> namesCache;
    private volatile long namesAt;

    public DeviceServiceImpl(DeviceMapper deviceMapper, FileStorage storage, ObjectMapper mapper,
                             ApplicationEventPublisher events) {
        this.deviceMapper = deviceMapper;
        this.storage = storage;
        this.mapper = mapper;
        this.events = events;
    }

    @Override
    public Map<String, String> displayNames() {
        Map<String, String> cached = namesCache;
        long now = System.currentTimeMillis();
        if (cached != null && now - namesAt < NAMES_TTL_MS) return cached;
        Map<String, String> names = new LinkedHashMap<>();
        for (DeviceVO d : deviceMapper.selectDisplayNames()) names.put(d.getMac(), d.getDisplayName());
        Map<String, String> fresh = Collections.unmodifiableMap(names);
        namesCache = fresh;
        namesAt = now;
        return fresh;
    }

    /** 이름이 바뀌면(커밋 뒤) 캐시를 비운다. 트랜잭션 밖에서 발행해도 바로 실행된다. */
    @TransactionalEventListener(fallbackExecution = true)
    public void onDeviceNameChanged(DeviceNameChangedEvent e) {
        namesCache = null;
    }

    @Override
    public List<DeviceVO> listDevices(DeviceSearchVO search) {
        List<DeviceVO> rows = deviceMapper.selectDevices(search);
        for (DeviceVO r : rows) fill(r);
        return rows;
    }

    @Override
    public DeviceDetailVO getDevice(String mac) {
        DeviceDetailVO row = deviceMapper.findDeviceDetail(mac);
        if (row == null) throw ApiException.notFound("장치를 찾을 수 없습니다: " + mac);
        fill(row);
        row.setConfigPayload(parseJson(row.getConfigPayloadJson()));
        row.setPacketCount(deviceMapper.countPacketsByMac(mac));
        return row;
    }

    /** JSON 컬럼을 객체로 풀고 진동 모델 요약을 {@code vibModels}로 바꾼다. */
    private void fill(DeviceVO r) {
        r.setKindView(parseJson(r.getKindViewJson()));
        r.setMeta(parseJson(r.getMetaJson()));
        Map<String, VibActiveModelVO> out = new LinkedHashMap<>();
        putVibModel(out, "PIEZO", r.getVibPiezo());
        putVibModel(out, "ADXL", r.getVibAdxl());
        r.setVibModels(out);
    }

    /** SQL의 {@code "모델ID|자동추론(0/1)|모델명"} 요약을 풀어 넣는다. */
    private static void putVibModel(Map<String, VibActiveModelVO> out, String type, String raw) {
        if (raw == null) return;
        String[] parts = raw.split("\\|", 3);
        if (parts.length < 3) return;
        VibActiveModelVO m = new VibActiveModelVO();
        m.setModelId(Values.toLongOr(parts[0], 0));
        m.setAutoInferEnabled("1".equals(parts[1]) || "true".equalsIgnoreCase(parts[1]));
        m.setModelName(parts[2]);
        out.put(type, m);
    }

    @Override
    public void patchDevice(String mac, DeviceUpdateRequest req) {
        if (req.getDisplayName() != null && req.getDisplayName().trim().length() > 100) {
            throw ApiException.badRequest("표시 이름은 100자 이하여야 합니다.");
        }
        if (req.getLocation() != null && req.getLocation().trim().length() > 100) {
            throw ApiException.badRequest("설치 위치는 100자 이하여야 합니다.");
        }
        deviceMapper.ensureDevice(mac);
        if (req.getDisplayName() != null) {
            deviceMapper.updateDisplayName(mac, req.getDisplayName().trim());
            events.publishEvent(new DeviceNameChangedEvent(mac));
        }
        if (req.getLocation() != null) {
            deviceMapper.updateLocation(mac, req.getLocation().trim());
        }
        if (req.getMeta() != null) {
            deviceMapper.updateMeta(mac, toJson(req.getMeta()));
        }
        events.publishEvent(new SiteRecheckRequested("device.patch:" + mac));
    }

    @Override
    @Transactional
    public boolean deleteDeviceName(String mac) {
        String photoFile = deviceMapper.findPhotoFile(mac);
        if (photoFile == null) throw ApiException.notFound("장치를 찾을 수 없습니다: " + mac);
        if (deviceMapper.countPacketsByMac(mac) == 0L) {
            deviceMapper.deletePlacementByMac(mac);
            deviceMapper.deleteSiteStateByMac(mac);
            deviceMapper.deleteSrssLimitByMac(mac);
            deviceMapper.deleteGroupDeviceByMac(mac);
            deviceMapper.deleteDevice(mac);
            storage.deleteSensorPhoto(photoFile);
            events.publishEvent(new DeviceNameChangedEvent(mac));
            events.publishEvent(new SiteRecheckRequested("device.delete:" + mac));
            return true;
        }
        deviceMapper.updateDisplayName(mac, "");
        events.publishEvent(new DeviceNameChangedEvent(mac));
        events.publishEvent(new SiteRecheckRequested("device.clearName:" + mac));
        return false;
    }

    @Override
    public void setVisible(String mac, boolean visible) {
        if (deviceMapper.updateVisible(mac, visible) == 0) throw ApiException.notFound("장치를 찾을 수 없습니다: " + mac);
        events.publishEvent(new SiteRecheckRequested("device.visible:" + mac));
    }

    @Override
    public void setKindView(String mac, Map<String, Object> kindView) {
        if (deviceMapper.updateKindView(mac, toJson(kindView == null ? Map.of() : kindView)) == 0) {
            throw ApiException.notFound("장치를 찾을 수 없습니다: " + mac);
        }
    }

    @Override
    public void saveSrssLimit(String mac, SrssLimitRequest b) {
        if (b == null || b.getLimitMmS() == null || b.getLimitMmS() <= 0) {
            throw ApiException.badRequest("limitMmS는 0보다 커야 합니다.");
        }
        if (b.getGoodMmS() != null && b.getGoodMmS() <= 0) {
            throw ApiException.badRequest("goodMmS는 0보다 커야 합니다.");
        }
        if (b.getCautionMmS() != null && b.getCautionMmS() <= 0) {
            throw ApiException.badRequest("cautionMmS는 0보다 커야 합니다.");
        }
        if ((b.getGoodMmS() == null) != (b.getCautionMmS() == null)) {
            throw ApiException.badRequest("goodMmS와 cautionMmS는 함께 입력하거나 함께 비워야 합니다.");
        }
        if (b.getGoodMmS() != null && !(b.getGoodMmS() < b.getCautionMmS() && b.getCautionMmS() < b.getLimitMmS())) {
            throw ApiException.badRequest("구간은 양호(goodMmS) < 주의(cautionMmS) < 위험(limitMmS) 순서여야 합니다.");
        }
        deviceMapper.upsertSrssLimit(mac, b.getLimitMmS(), b.getGoodMmS(), b.getCautionMmS());
        events.publishEvent(new SiteRecheckRequested("device.srssLimit:" + mac));
    }

    @Override
    public boolean saveActiveModel(String mac, ModelAssignRequest req) {
        deviceMapper.ensureDevice(mac);
        Long modelId = req.getModelId();
        if (modelId != null) {
            AiModelVO m = deviceMapper.findModelBasicById(modelId);
            if (m == null) throw ApiException.notFound("모델을 찾을 수 없습니다: " + modelId);
            if (!"*".equals(m.getMac()) && !mac.equals(m.getMac())) {
                throw ApiException.badRequest("해당 센서에 적용할 수 없는 전용 모델입니다.");
            }
            if (!"ready".equals(m.getStatus())) {
                throw ApiException.badRequest("학습이 완료(ready)된 모델만 적용할 수 있습니다.");
            }
            if ("vibration".equals(m.getSensorDomain())) {
                throw ApiException.badRequest("진동 모델은 진동 모델 지정(/vib-model)으로 적용하세요.");
            }
        }
        boolean enabled = req.getAutoInferEnabled() == null || req.getAutoInferEnabled();
        deviceMapper.updateActiveModel(mac, enabled, modelId);
        return enabled;
    }

    @Override
    public List<VibActiveModelVO> vibActiveModels(String mac) {
        return deviceMapper.selectVibActiveModels(mac);
    }

    @Override
    public String saveVibModel(String mac, ModelAssignRequest req) {
        String type = Values.str(req.getSensorType()).toUpperCase(Locale.ROOT);
        if (!type.equals("PIEZO") && !type.equals("ADXL")) throw ApiException.badRequest("sensorType은 PIEZO 또는 ADXL이어야 합니다.");
        deviceMapper.ensureDevice(mac);
        Long modelId = req.getModelId() == null || req.getModelId() <= 0 ? null : req.getModelId();
        boolean enabled = req.getAutoInferEnabled() == null || req.getAutoInferEnabled();
        if (modelId == null) {
            deviceMapper.deleteVibActiveModel(mac, type);
            return type;
        }
        AiModelVO m = deviceMapper.findModelBasicById(modelId);
        if (m == null) throw ApiException.notFound("모델을 찾을 수 없습니다: " + modelId);
        if (!"vibration".equals(m.getSensorDomain())) throw ApiException.badRequest("진동 모델이 아닙니다.");
        if (!type.equals(m.getSensorType())) {
            throw ApiException.badRequest(m.getSensorType() + " 모델은 " + type + " 센서에 적용할 수 없습니다.");
        }
        if (!mac.equals(m.getMac())) throw ApiException.badRequest("해당 센서에 적용할 수 없는 전용 모델입니다.");
        if (!"ready".equals(m.getStatus())) {
            throw ApiException.badRequest("학습이 완료(ready)된 모델만 적용할 수 있습니다.");
        }
        deviceMapper.upsertVibActiveModel(mac, type, modelId, enabled);
        return type;
    }

    @Override
    public String lastSensor(String mac) {
        return deviceMapper.findLastSensorByMac(mac);
    }

    @Override
    public Long activeModelId(String mac) {
        return deviceMapper.findActiveModelIdByMac(mac);
    }

    @Override
    public FileStorage.StoredFile loadPhoto(String mac) {
        String file = deviceMapper.findPhotoFile(mac);
        if (file == null || file.isBlank()) {
            throw ApiException.notFound("센서 사진이 없습니다.");
        }
        return storage.loadSensorPhoto(file);
    }

    @Override
    public String savePhoto(String mac, String originalName, byte[] bytes) {
        deviceMapper.ensureDevice(mac);
        String prev = deviceMapper.findPhotoFile(mac);
        String stored = storage.saveSensorPhoto(mac, originalName, bytes);
        deviceMapper.updatePhotoFile(mac, stored);
        if (prev != null && !prev.equals(stored)) {
            storage.deleteSensorPhoto(prev);
        }
        return stored;
    }

    @Override
    public void deletePhoto(String mac) {
        String prev = deviceMapper.findPhotoFile(mac);
        if (prev == null) throw ApiException.notFound("장치를 찾을 수 없습니다: " + mac);
        deviceMapper.updatePhotoFile(mac, "");
        storage.deleteSensorPhoto(prev);
    }

    /** JSON 컬럼 문자열 → 객체(실패하면 원문). */
    private Object parseJson(String s) {
        if (s == null || s.isBlank()) return s;
        try {
            return mapper.readValue(s, Object.class);
        } catch (Exception ignored) {
            return s;
        }
    }

    private String toJson(Object v) {
        try {
            return mapper.writeValueAsString(v);
        } catch (Exception ex) {
            throw new IllegalArgumentException("JSON 직렬화 실패: " + ex.getMessage(), ex);
        }
    }
}
