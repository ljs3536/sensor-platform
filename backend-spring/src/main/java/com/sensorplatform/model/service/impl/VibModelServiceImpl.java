package com.sensorplatform.model.service.impl;

import com.sensorplatform.analysis.mapper.PacketMapper;
import com.sensorplatform.analysis.service.DspService;
import com.sensorplatform.common.client.InternalApiClient;
import com.sensorplatform.common.error.ApiException;
import com.sensorplatform.common.security.AppUserPrincipal;
import com.sensorplatform.common.support.Values;
import com.sensorplatform.dsp.DspError;
import com.sensorplatform.dsp.VibFeatures;
import com.sensorplatform.dsp.VibrationEngine;
import com.sensorplatform.model.dto.InferResponse;
import com.sensorplatform.model.dto.TrainStartResponse;
import com.sensorplatform.model.mapper.ModelMapper;
import com.sensorplatform.model.service.ModelService;
import com.sensorplatform.model.service.VibModelService;
import com.sensorplatform.model.vo.AiInferVO;
import com.sensorplatform.model.vo.AiModelVO;
import com.sensorplatform.model.vo.ModelPacketVO;
import com.sensorplatform.model.vo.TrainingJobVO;
import com.sensorplatform.stats.mapper.StatsMapper;
import com.sensorplatform.stats.service.StatsService;
import com.sensorplatform.stats.vo.StatProfileVO;
import com.sensorplatform.system.service.SettingStore;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/** {@link VibModelService} 구현. */
@Service("vibModelService")
public class VibModelServiceImpl implements VibModelService {

    private static final Logger log = LoggerFactory.getLogger(VibModelServiceImpl.class);

    private final ModelMapper modelMapper;
    private final PacketMapper packetMapper;
    private final StatsMapper statsMapper;
    private final StatsService stats;
    private final DspService dsp;
    private final TransactionTemplate tx;
    private final InternalApiClient internal;
    private final SettingStore settings;

    public VibModelServiceImpl(ModelMapper modelMapper, PacketMapper packetMapper, StatsMapper statsMapper, StatsService stats,
                           DspService dsp, TransactionTemplate tx, InternalApiClient internal, SettingStore settings) {
        this.modelMapper = modelMapper;
        this.packetMapper = packetMapper;
        this.statsMapper = statsMapper;
        this.stats = stats;
        this.dsp = dsp;
        this.tx = tx;
        this.internal = internal;
        this.settings = settings;
    }

    @Override


    public VibSettings vibSettings() {
        return VibSettings.of(settings.getMap(SETTING_KEY));
    }

    @Override


    public void saveVibSettings(VibSettings s) {
        settings.put(SETTING_KEY, s.toMap());
    }

    /** 활성 통계 기준(id, settings). 없으면 공장 기본 통계 설정. */
    @SuppressWarnings("unchecked")
    @Override
    public Map<String, Object> activeStatSettings() {
        long id = stats.activeProfileId();
        if (id > 0) {
            StatProfileVO row = statsMapper.findStatProfileById(id);
            Object parsed = row == null ? null : settings.parseJson(row.getSettingsJson());
            if (parsed instanceof Map<?, ?> m) {
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("id", id);
                out.put("settings", (Map<String, Object>) m);
                return out;
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", null);
        out.put("settings", VibrationEngine.defaultStatProfileSettings(dsp.settings()));
        return out;
    }

    /** PIEZO 패킷 ID 또는 ADXL 세트 키로 표본을 읽는다(다른 MAC·종류는 제외, ADXL은 3축이 다 있는 세트만). */
    @Override
    public List<Sample> loadSamples(String mac, String sensorType, List<Long> packetIds, List<String> setKeys) {
        if ("ADXL".equals(sensorType)) {
            if (setKeys == null || setKeys.isEmpty()) return List.of();
            return VibModelService.groupAdxl(packetMapper.selectAdxlSetPacketsForDsp(mac, setKeys));
        }
        if (packetIds == null || packetIds.isEmpty()) return List.of();
        List<Sample> out = new ArrayList<>();
        for (Map<String, Object> row : packetMapper.selectPacketsForDsp(packetIds)) {
            if (!mac.equals(Values.str(row.get("mac"))) || !"PIEZO".equalsIgnoreCase(Values.str(row.get("sensor_type")))) continue;
            out.add(VibModelService.piezoSample(row));
        }
        return out;
    }

    /**
     * 진동 표본을 특징으로 바꿔 {@code ai_model}(training)을 기록하고 sensor-ai에 비동기 학습을 요청한다.
     * 손상 표본·유휴(설비 정지) 표본은 빼고, 남은 건수가 최소 건수에 못 미치면 400.
     */
    @SuppressWarnings("unchecked")
    @Override
    public TrainStartResponse startTraining(AppUserPrincipal user, TrainRequest r) {
        List<Sample> samples = loadSamples(r.mac(), r.sensorType(), r.packetIds(), r.setKeys());
        Map<String, Object> stat = activeStatSettings();
        Map<String, Object> statSettings = (Map<String, Object>) stat.get("settings");
        Long profileId = stat.get("id") instanceof Number n ? n.longValue() : null;

        int broken = 0;
        List<Sample> decodable = new ArrayList<>();
        for (Sample s : samples) {
            try {
                VibFeatures.buildConfig(r.sensorType(), r.arch(), statSettings, List.of(s.measurement()), profileId);
                decodable.add(s);
            } catch (DspError ex) {
                broken++;
            }
        }
        if (decodable.size() < ModelService.MIN_TRAIN_PACKETS) {
            throw ApiException.badRequest("유효한 " + r.sensorType() + " 학습 데이터가 부족합니다 (" + decodable.size() + "건, 손상 " + broken + "건).");
        }
        Map<String, Object> cfg;
        try {
            cfg = VibFeatures.buildConfig(r.sensorType(), r.arch(), statSettings, decodable.stream().map(Sample::measurement).toList(),
                profileId);
        } catch (DspError ex) {
            throw ApiException.badRequest(ex.getMessage());
        }
        VibSettings vs = vibSettings();
        int idle = 0;
        List<Sample> used = new ArrayList<>();
        List<List<List<Double>>> features = new ArrayList<>();
        for (Sample s : decodable) {
            try {
                if (vs.minSrssMmS() > 0 && VibFeatures.srssMms(s.measurement(), cfg) < vs.minSrssMmS()) {
                    idle++;
                    continue;
                }
                features.add(VibFeatures.features(s.measurement(), cfg));
                used.add(s);
            } catch (DspError ex) {
                broken++;
            }
        }
        if (features.size() < ModelService.MIN_TRAIN_PACKETS) {
            throw ApiException.badRequest("학습에 쓸 수 있는 표본이 " + features.size() + "건뿐입니다(최소 " + ModelService.MIN_TRAIN_PACKETS
                + "건). 설비 정지로 본 표본 " + idle + "건(SRSS < " + vs.minSrssMmS() + " mm/s), 손상 " + broken + "건.");
        }

        String fileKey = "m_" + UUID.randomUUID().toString().replace("-", "").toLowerCase(Locale.ROOT);
        String cfgJson = settings.toJson(cfg);
        List<ModelPacketVO> packetItems = new ArrayList<>();
        for (Sample s : used) {
            for (Long id : s.packetIds()) {
                ModelPacketVO it = new ModelPacketVO();
                it.setPacketId(id);
                it.setSetKey(s.setKey());
                packetItems.add(it);
            }
        }

        Long modelId = tx.execute(status -> {
            modelMapper.lockDefaultModelForUpdate(ModelService.DEFAULT_FILE_KEY);
            TrainingJobVO busy = modelMapper.findBusyTrainingModel();
            if (busy != null) {
                throw ApiException.conflict("TRAINING_IN_PROGRESS",
                    "다른 모델이 학습 중입니다: '" + busy.getName() + "'. 끝나거나 취소한 뒤 다시 시도하세요.");
            }
            if (modelMapper.countModelByName(r.name()) > 0) {
                throw ApiException.conflict("DUPLICATE_NAME", "같은 이름의 모델이 있습니다: " + r.name());
            }
            AiModelVO model = new AiModelVO();
            model.setName(r.name());
            model.setMac(r.mac());
            model.setFileKey(fileKey);
            model.setSensorType(r.sensorType());
            model.setSensorDomain(VibFeatures.DOMAIN);
            model.setModelArch(r.arch());
            model.setModelType(VibFeatures.ARCH_HOKO.equals(r.arch()) ? "HOKO" : "CNN");
            model.setParamsJson(settings.toJson(r.params()));
            model.setPreprocessConfigJson(cfgJson);
            model.setSampleCount(features.size());
            model.setCreatedBy(user.getId());
            modelMapper.insertModel(model);
            long id = model.getId();
            modelMapper.insertModelPacketsWithSet(id, packetItems);
            return id;
        });

        Map<String, Object> reqBody = new LinkedHashMap<>();
        reqBody.put("modelId", modelId);
        reqBody.put("fileKey", fileKey);
        reqBody.put("arch", r.arch());
        reqBody.put("channels", VibFeatures.channels(r.sensorType()));
        reqBody.put("features", features);
        reqBody.put("params", r.params());
        try {
            internal.callCompute(HttpMethod.POST, "/internal/ai/train", reqBody, Duration.ofSeconds(30));
        } catch (ApiException ex) {
            modelMapper.markTrainingFailed(modelId, "학습 시작 실패: " + ex.getMessage());
            if (ex.getStatus() == HttpStatus.CONFLICT) {
                throw ApiException.conflict("TRAINING_IN_PROGRESS", "AI 서버에서 다른 학습이 진행 중입니다: " + ex.getMessage());
            }
            throw ex;
        }
        log.info("Vibration model {} training requested: {} {} samples (idle {}, broken {})", modelId, r.sensorType(),
            features.size(), idle, broken);
        TrainStartResponse out = new TrainStartResponse();
        out.setModelId(modelId);
        out.setPacketCount(features.size());
        out.with("excludedIdle", idle);
        out.with("excludedBroken", broken);
        out.setArch(r.arch());
        out.with("bins", cfg.get("bins"));
        out.with("fMaxHz", cfg.get("fMaxHz"));
        out.with("samples", cfg.get("samples"));
        out.with("fsHz", cfg.get("fsHz"));
        return out;
    }

    /** {@code ai_model.preprocess_config}(파싱 전 문자열 또는 맵). */
    @Override
    public Map<String, Object> configOf(AiModelVO model) {
        Object snapshot = model.getPreprocessSnapshot() != null
            ? model.getPreprocessSnapshot() : settings.parseJson(model.getPreprocessConfigJson());
        Map<String, Object> cfg = Values.asMap(snapshot);
        if (cfg == null || cfg.isEmpty()) throw ApiException.badRequest("이 모델에는 진동 전처리 설정이 없습니다.");
        return cfg;
    }

    /** 진동 모델로 표본 1건(PIEZO packetId 또는 ADXL setKey)을 수동 추론해 {@code ai_infer}에 기록한다. */
    @Override
    public InferResponse inferManual(AppUserPrincipal user, AiModelVO model, String mac, Long packetId, String setKey) {
        String sensorType = VibModelService.normType(model.getSensorType());
        List<Sample> samples = "ADXL".equals(sensorType)
            ? loadSamples(mac, sensorType, null, setKey == null ? List.of() : List.of(setKey))
            : loadSamples(mac, sensorType, packetId == null ? List.of() : List.of(packetId), null);
        if (samples.isEmpty()) {
            throw ApiException.badRequest("ADXL".equals(sensorType)
                ? "X·Y·Z가 모두 있는 ADXL 세트를 찾을 수 없습니다: " + setKey
                : "PIEZO 패킷을 찾을 수 없습니다: " + packetId);
        }
        Sample s = samples.get(0);
        Map<String, Object> cfg = configOf(model);
        List<List<Double>> features;
        double srss;
        try {
            features = VibFeatures.features(s.measurement(), cfg);
            srss = VibFeatures.srssMms(s.measurement(), cfg);
        } catch (DspError ex) {
            throw ApiException.badRequest(ex.getMessage());
        }
        InferResult res = VibModelService.callInfer(internal, model.getFileKey(), features);
        Double threshold = model.getThreshold();
        boolean anomaly = threshold != null && res.score() >= threshold;

        AiInferVO row = new AiInferVO();
        row.setPacketId(s.representativeId());
        row.setSetKey(s.setKey());
        row.setModelId(model.getId());
        row.setSensorDomain(VibFeatures.DOMAIN);
        row.setModelName(model.getName());
        row.setMac(s.mac());
        row.setSource("manual");
        row.setScore(res.score());
        row.setThreshold(threshold);
        row.setAnomaly(anomaly);
        row.setDetailJson(res.detail() == null ? null : settings.toJson(res.detail()));
        row.setCreatedBy(user.getId());
        modelMapper.insertAiInfer(row);

        InferResponse out = new InferResponse();
        out.setInferId(row.getId());
        out.setModelId(model.getId());
        out.setModelName(model.getName());
        out.setPacketId(s.representativeId());
        out.with("setKey", s.setKey());
        out.setMac(s.mac());
        out.setScore(res.score());
        out.setThreshold(threshold);
        out.setAnomaly(anomaly);
        out.setDetail(res.detail());
        out.with("srssMms", srss);
        VibSettings vs = vibSettings();
        out.with("idle", vs.minSrssMmS() > 0 && srss < vs.minSrssMmS());
        return out;
    }
}
