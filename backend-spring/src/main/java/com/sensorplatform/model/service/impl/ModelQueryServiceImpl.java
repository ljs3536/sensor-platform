package com.sensorplatform.model.service.impl;

import com.sensorplatform.analysis.service.DspService;
import com.sensorplatform.common.client.InternalApiClient;
import com.sensorplatform.common.dto.ItemsResponse;
import com.sensorplatform.common.dto.PageResponse;
import com.sensorplatform.common.security.AppUserPrincipal;
import com.sensorplatform.common.support.Values;
import com.sensorplatform.device.mapper.DeviceMapper;
import com.sensorplatform.device.vo.VibActiveModelVO;
import com.sensorplatform.model.dto.ModelStatusResponse;
import com.sensorplatform.model.dto.ModelStatusResponse.AiServerStatus;
import com.sensorplatform.model.dto.ModelStatusResponse.TrainLimits;
import com.sensorplatform.model.dto.SampleIdListResponse;
import com.sensorplatform.model.dto.TrainStatusResponse;
import com.sensorplatform.model.mapper.ModelMapper;
import com.sensorplatform.model.service.ModelQueryService;
import com.sensorplatform.model.service.ModelService;
import com.sensorplatform.model.service.VibModelService;
import com.sensorplatform.model.vo.AiModelConfigVO;
import com.sensorplatform.model.vo.AiModelVO;
import com.sensorplatform.model.vo.InferHistorySearchVO;
import com.sensorplatform.model.vo.InferHistoryVO;
import com.sensorplatform.model.vo.ModelDetailVO;
import com.sensorplatform.model.vo.ModelListItemVO;
import com.sensorplatform.model.vo.ModelPacketVO;
import com.sensorplatform.model.vo.SampleSearchVO;
import com.sensorplatform.model.vo.TrainingJobVO;
import com.sensorplatform.model.vo.UltraPacketVO;
import com.sensorplatform.model.vo.VibSampleInferVO;
import com.sensorplatform.model.vo.VibSampleVO;
import com.sensorplatform.system.service.SettingStore;
import com.sensorplatform.user.service.AccessControlService;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.BeanUtils;
import org.springframework.stereotype.Service;

/** {@link ModelQueryService} 구현. */
@Service("modelQueryService")
public class ModelQueryServiceImpl implements ModelQueryService {

    /** 전역 초음파 자동 추론 설정 키 */
    private static final String KEY_AUTO_INFER = "auto_infer";

    private final ModelMapper modelMapper;
    private final DeviceMapper deviceMapper;
    private final AccessControlService access;
    private final ModelService models;
    private final VibModelService vib;
    private final DspService dsp;
    private final SettingStore settings;
    private final InternalApiClient internal;

    public ModelQueryServiceImpl(ModelMapper modelMapper, DeviceMapper deviceMapper, AccessControlService access,
                                 ModelService models, VibModelService vib, DspService dsp, SettingStore settings,
                                 InternalApiClient internal) {
        this.modelMapper = modelMapper;
        this.deviceMapper = deviceMapper;
        this.access = access;
        this.models = models;
        this.vib = vib;
        this.dsp = dsp;
        this.settings = settings;
        this.internal = internal;
    }

    // ---------------- 상태 ----------------
    @Override
    public ModelStatusResponse status() {
        Map<String, Object> ready = internal.probeReady(true, Duration.ofSeconds(4));
        Map<String, Object> autoInfer = settings.getMap(KEY_AUTO_INFER);
        AiModelConfigVO def = modelMapper.findDefaultModel();
        if (def != null) models.normalizeRow(def);
        TrainingJobVO job = modelMapper.findLatestTrainingModel();
        if (job != null) {
            models.syncTrainingStatus(job.getId());
            job = modelMapper.findLatestTrainingModel();
        }
        if (job != null) {
            Map<String, Object> active = Values.asMap(ready.get("active_train"));
            if (active != null && Values.toLongOr(active.get("modelId"), -1) == job.getId()) {
                job.setElapsedSeconds(active.get("elapsedSeconds"));
                job.setRunning(true);
            } else {
                job.setRunning(Boolean.TRUE.equals(ready.get("reachable")) ? Boolean.FALSE : null);
            }
        }
        AiServerStatus server = new AiServerStatus();
        server.setOk(Boolean.TRUE.equals(ready.get("ok")));
        server.setReachable(Boolean.TRUE.equals(ready.get("reachable")));
        server.setRole(ready.getOrDefault("role", ""));
        server.setInferWorkers(ready.getOrDefault("infer_workers", Map.of()));
        server.setTrainWorkers(ready.getOrDefault("train_workers", Map.of()));
        TrainLimits limits = new TrainLimits();
        limits.setMinTrainPackets(ModelService.MIN_TRAIN_PACKETS);
        limits.setMaxTrainPackets(ModelService.MAX_TRAIN_PACKETS);

        ModelStatusResponse out = new ModelStatusResponse();
        out.setAiServer(server);
        out.setAutoInferEnabled(autoInfer == null || Values.bool(autoInfer.get("enabled"), true));
        out.setVibAutoInfer(vib.vibSettings());
        out.setDefaultModel(def);
        out.setJob(job);
        out.setLimits(limits);
        return out;
    }

    @Override
    public void saveAutoInfer(boolean enabled) {
        settings.put(KEY_AUTO_INFER, Map.of("enabled", enabled));
    }

    // ---------------- 초음파 패킷 ----------------
    @Override
    public PageResponse<UltraPacketVO> listUltraPackets(SampleSearchVO search, int page, int size) {
        PageResponse<UltraPacketVO> out = PageResponse.of(modelMapper.countUltraPackets(search), page, size);
        search.setLimit(size);
        search.setOffset(out.offset());
        out.setRows(modelMapper.selectUltraPackets(search));
        return out;
    }

    @Override
    public SampleIdListResponse listUltraPacketIds(SampleSearchVO search) {
        long total = modelMapper.countUltraPackets(search);
        search.setLimit(IDS_LIMIT);
        List<List<Object>> ids = new ArrayList<>();
        for (UltraPacketVO r : modelMapper.selectUltraPacketIds(search)) {
            ids.add(List.of(r.getId(), Values.fmt(Values.toLdt(r.getReceivedAt()))));
        }
        return idList(total, ids);
    }

    private static SampleIdListResponse idList(long total, List<List<Object>> ids) {
        SampleIdListResponse out = new SampleIdListResponse();
        out.setTotal(total);
        out.setLimit(IDS_LIMIT);
        out.setIds(ids);
        return out;
    }

    @Override
    public Map<String, Object> packetDetail(long packetId, String mac) {
        Map<String, Object> computed = dsp.ultrasonic(List.of(packetId), null);
        Map<String, Object> out = new LinkedHashMap<>();
        if (computed.get("items") instanceof List<?> list && !list.isEmpty() && list.get(0) instanceof Map<?, ?> first) {
            first.forEach((k, v) -> out.put(String.valueOf(k), v));
        }
        out.put("id", packetId);
        out.put("mac", mac);
        out.put("dbFormula", computed.get("dbFormula"));
        out.put("history", modelMapper.selectPacketInferHistory(packetId));
        return out;
    }

    // ---------------- 모델 목록 · 상세 ----------------
    @Override
    public ItemsResponse<ModelListItemVO> listModels(AppUserPrincipal user, String mac, String domain) {
        boolean byDevice = !mac.isEmpty();
        Map<String, Long> vibActive = new LinkedHashMap<>();
        Long activeId = null;
        Set<String> allowed = Set.of();
        if (byDevice) {
            activeId = deviceMapper.findActiveModelIdByMac(mac);
            for (VibActiveModelVO a : deviceMapper.selectVibActiveModels(mac)) {
                vibActive.put(a.getSensorType(), a.getModelId());
            }
        } else if (!user.isAdmin()) {
            allowed = access.allowedMacs(user);
        }
        List<ModelListItemVO> rows = modelMapper.selectModels(domain, mac, user.isAdmin(), allowed);
        for (ModelListItemVO r : rows) {
            models.normalizeRow(r);
            r.setPreprocess(preprocessSummary(r));
            if (!byDevice) continue;
            if (ModelService.isVibration(r)) {
                r.setIsActive(r.getId().equals(vibActive.get(r.getSensorType())));
            } else {
                r.setIsActive(activeId == null ? ModelService.isDefault(r) : activeId.equals(r.getId()));
            }
        }
        ItemsResponse<ModelListItemVO> out = ItemsResponse.of(rows);
        return byDevice ? out.with("activeModelId", activeId).with("vibActive", vibActive) : out;
    }

    /** 화면용 전처리 요약: 진동은 스냅샷 요약, 초음파 HOKO는 스냅샷 그대로(요약 문구 포함), 초음파 ProtoNet은 없음. */
    private static Map<String, Object> preprocessSummary(AiModelVO model) {
        Map<String, Object> cfg = Values.asMap(model.getPreprocessSnapshot());
        if (cfg == null) return null;
        return ModelService.isVibration(model) ? VibModelService.configSummary(cfg) : cfg;
    }

    @Override
    public ModelDetailVO modelDetail(AppUserPrincipal user, long id) {
        ModelDetailVO m = models.requireModel(user, id);
        m.setTrainScores(settings.parseJson(modelMapper.findModelTrainScores(id)));
        m.setPacketCount(modelMapper.countModelPackets(id));
        Set<String> allowed = user.isAdmin() ? Set.of() : access.allowedMacs(user);
        m.setAppliedDevices(modelMapper.selectAppliedDevices(id, ModelService.isVibration(m), ModelService.isDefault(m),
            user.isAdmin(), allowed));
        m.setPreprocess(preprocessSummary(m));
        m.setInferStats(modelMapper.selectModelInferStats(id, user.isAdmin(), allowed));
        return m;
    }

    @Override
    public List<ModelPacketVO> modelPackets(long id) {
        return modelMapper.selectModelPackets(id);
    }

    @Override
    public TrainStatusResponse trainStatus(AppUserPrincipal user, long id) {
        AiModelVO m = models.requireModel(user, id);
        if ("training".equals(m.getStatus())) {
            models.syncTrainingStatus(id);
            m = models.requireModel(user, id);
        }
        TrainStatusResponse out = new TrainStatusResponse();
        BeanUtils.copyProperties(m, out);
        if ("training".equals(m.getStatus())) {
            Map<String, Object> ready = internal.probeReady(true, Duration.ofSeconds(4));
            Map<String, Object> active = Values.asMap(ready.get("active_train"));
            boolean running = active != null && Values.toLongOr(active.get("modelId"), -1) == id;
            out.with("running", running)
                .with("elapsedSeconds", running ? active.get("elapsedSeconds") : null)
                .with("aiServerReachable", Boolean.TRUE.equals(ready.get("reachable")));
        }
        return out;
    }

    // ---------------- 추론 이력 ----------------
    @Override
    public PageResponse<InferHistoryVO> listInferHistory(InferHistorySearchVO search, int page, int size) {
        PageResponse<InferHistoryVO> out = PageResponse.of(modelMapper.countInferHistory(search), page, size);
        search.setLimit(size);
        search.setOffset(out.offset());
        List<InferHistoryVO> rows = modelMapper.selectInferHistory(search);
        for (InferHistoryVO r : rows) r.setDetailJson(settings.parseJson(r.getDetailRaw()));
        out.setRows(rows);
        return out;
    }

    @Override
    public int deleteManualHistory(Collection<Long> ids, String mac, Long modelId, String domain, boolean isAdmin, Collection<String> allowedMacs) {
        return modelMapper.deleteManualInferHistory(ids, mac, modelId, domain, isAdmin, allowedMacs);
    }

    // ---------------- 진동 표본 ----------------
    @Override
    public PageResponse<VibSampleVO> listVibSamples(SampleSearchVO search, int page, int size) {
        PageResponse<VibSampleVO> out = PageResponse.of(modelMapper.countVibSamples(search), page, size);
        search.setLimit(size);
        search.setOffset(out.offset());
        List<VibSampleVO> rows = modelMapper.selectVibSamples(search);
        for (VibSampleVO r : rows) {
            r.setDetailJson(settings.parseJson(r.getDetailRaw()));
            r.setTDetail(settings.parseJson(r.getTDetailRaw()));
        }
        out.setRows(rows);
        return out.with("sensorType", search.getSensorType());
    }

    @Override
    public SampleIdListResponse listVibSampleIds(SampleSearchVO search) {
        long total = modelMapper.countVibSamples(search);
        search.setLimit(IDS_LIMIT);
        search.setOffset(0L);
        List<List<Object>> ids = new ArrayList<>();
        for (VibSampleVO r : modelMapper.selectVibSamples(search)) {
            ids.add(List.of(Values.str(r.getSampleKey()), Values.fmt(Values.toLdt(r.getReceivedAt()))));
        }
        return idList(total, ids);
    }

    @Override
    public List<VibSampleInferVO> vibSampleHistory(String mac, Long packetId, String setKey) {
        List<VibSampleInferVO> rows = modelMapper.selectVibSampleInferHistory(mac, packetId, setKey);
        for (VibSampleInferVO r : rows) r.setDetailJson(settings.parseJson(r.getDetailRaw()));
        return rows;
    }
}
