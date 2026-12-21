package com.sensorplatform.model.service.impl;

import com.sensorplatform.analysis.mapper.PacketMapper;
import com.sensorplatform.common.client.InternalApiClient;
import com.sensorplatform.common.dto.OkResponse;
import com.sensorplatform.common.error.ApiException;
import com.sensorplatform.common.security.AppUserPrincipal;
import com.sensorplatform.common.support.Values;
import com.sensorplatform.dsp.DspError;
import com.sensorplatform.model.dto.InferResponse;
import com.sensorplatform.model.dto.TrainStartResponse;
import com.sensorplatform.model.mapper.ModelMapper;
import com.sensorplatform.model.service.ModelService;
import com.sensorplatform.model.vo.AiInferVO;
import com.sensorplatform.model.vo.AiModelVO;
import com.sensorplatform.model.vo.ModelDetailVO;
import com.sensorplatform.model.vo.TrainingJobVO;
import com.sensorplatform.system.service.SettingStore;
import com.sensorplatform.user.service.AccessControlService;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/** {@link ModelService} 구현. */
@Service("modelService")
public class ModelServiceImpl implements ModelService {

    private static final Logger log = LoggerFactory.getLogger(ModelServiceImpl.class);
    /** 학습 접수 후 sensor-ai가 모르는 상태(unknown)를 '유실'로 판정하기까지의 유예(초). */
    static final long UNKNOWN_TRAIN_GRACE_S = 60;

    private final ModelMapper modelMapper;
    private final PacketMapper packetMapper;
    private final TransactionTemplate tx;
    private final AccessControlService access;
    private final InternalApiClient internal;
    private final SettingStore settings;

    public ModelServiceImpl(
            ModelMapper modelMapper,
            PacketMapper packetMapper,
            TransactionTemplate tx,
            AccessControlService access,
            InternalApiClient internal,
            SettingStore settings) {
        this.modelMapper = modelMapper;
        this.packetMapper = packetMapper;
        this.tx = tx;
        this.access = access;
        this.internal = internal;
        this.settings = settings;
    }

    /** 모델 행 조회 + 접근 권한 검증. 공용 기본 모델(mac='*')은 모두 조회 가능, 전용 모델은 해당 MAC 권한 필요. */
    @Override
    public ModelDetailVO requireModel(AppUserPrincipal user, long id) {
        ModelDetailVO m = modelMapper.findModelById(id);
        if (m == null) throw ApiException.notFound("모델을 찾을 수 없습니다: " + id);
        if (!"*".equals(m.getMac())) {
            access.requireMacAccess(user, m.getMac());
        }
        normalizeRow(m);
        return m;
    }

    /** {@code ai_model} 조회 행의 JSON 원문({@code *Json})을 객체로 풀어 채운다. */
    @Override
    public void normalizeRow(AiModelVO m) {
        m.setParams(settings.parseJson(m.getParamsJson()));
        m.setPreprocessSnapshot(settings.parseJson(m.getPreprocessConfigJson()));
        m.setFeatureMeta(settings.parseJson(m.getFeatureMetaJson()));
    }

    /**
     * 선택된 초음파 패킷을 Java에서 디코딩해 특징 배열을 만든 뒤, {@code ai_model}(status=training)을 DB에 기록하고
     * DB 미접근 {@code sensor-ai}에 비동기 학습을 요청한다.
     */
    @Override
    public TrainStartResponse startTraining(AppUserPrincipal user, TrainRequest r) {
        List<Map<String, Object>> rows = packetMapper.selectPacketsForDsp(r.packetIds());
        List<List<Double>> features = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            if (!"ULTRASONIC".equalsIgnoreCase(String.valueOf(row.get("sensor_type")))) continue;
            try {
                features.add(ModelService.decodeUltraFeatures(row.get("sensor_data_hex")));
            } catch (DspError ignored) {
                // 손상 패킷은 제외하고 유효 건수로 검증한다.
            }
        }
        if (features.size() < MIN_TRAIN_PACKETS) {
            throw ApiException.badRequest("유효한 초음파 학습 데이터가 부족합니다 (" + features.size() + "건).");
        }

        String fileKey = "m_" + UUID.randomUUID().toString().replace("-", "").toLowerCase();
        String paramsJson = settings.toJson(r.params());
        boolean hoko = ARCH_ULTRA_HOKO.equals(r.arch());

        Long modelId = tx.execute(status -> {
            modelMapper.lockDefaultModelForUpdate(DEFAULT_FILE_KEY);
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
            model.setParamsJson(paramsJson);
            model.setSampleCount(features.size());
            model.setCreatedBy(user.getId());
            if (hoko) {
                model.setModelArch(ARCH_ULTRA_HOKO);
                model.setModelType("HOKO");
                model.setPreprocessConfigJson(settings.toJson(ModelService.ultraHokoConfig()));
            }
            modelMapper.insertModel(model);
            long id = model.getId();
            modelMapper.insertModelPackets(id, r.packetIds());
            return id;
        });

        Map<String, Object> reqBody = new LinkedHashMap<>();
        reqBody.put("modelId", modelId);
        reqBody.put("fileKey", fileKey);
        if (hoko) {
            // HOKO는 채널 묶음 입력: [샘플][채널 ULTRASONIC][320]
            reqBody.put("arch", ARCH_ULTRA_HOKO);
            reqBody.put("channels", ULTRA_CHANNELS);
            reqBody.put("features", features.stream().map(List::of).toList());
        } else {
            reqBody.put("features", features);
        }
        reqBody.put("params", r.params());
        try {
            internal.callCompute(HttpMethod.POST, "/internal/ai/train", reqBody, Duration.ofSeconds(15));
        } catch (ApiException ex) {
            modelMapper.markTrainingFailed(modelId, "학습 시작 실패: " + ex.getMessage());
            if (ex.getStatus() == HttpStatus.CONFLICT) {
                throw ApiException.conflict("TRAINING_IN_PROGRESS", "AI 서버에서 다른 학습이 진행 중입니다: " + ex.getMessage());
            }
            throw ex;
        }
        TrainStartResponse out = new TrainStartResponse();
        out.setModelId(modelId);
        out.setPacketCount(features.size());
        out.setArch(hoko ? ARCH_ULTRA_HOKO : ARCH_ULTRA);
        return out;
    }

    // ---------------- 학습 완료/실패 동기화 ----------------
    /** {@code sensor-ai}의 학습 진행/완료 결과를 조회해 DB {@code ai_model}에 반영한다. */
    @Override
    public Map<String, Object> syncTrainingStatus(long modelId) {
        try {
            Map<String, Object> st = internal.callCompute(
                HttpMethod.GET, "/internal/ai/train/" + modelId, null, Duration.ofSeconds(5));
            String status = String.valueOf(st.getOrDefault("status", "unknown"));
            if ("ready".equals(status)) {
                AiModelVO done = new AiModelVO();
                done.setId(modelId);
                done.setSampleCount(toIntOr(st.get("sampleCount"), 0));
                done.setScoreMin(toDoubleObj(st.get("scoreMin")));
                done.setScoreMax(toDoubleObj(st.get("scoreMax")));
                done.setScoreMean(toDoubleObj(st.get("scoreMean")));
                done.setThreshold(toDoubleObj(st.get("threshold")));
                done.setTrainScoresJson(settings.toJson(st.getOrDefault("trainScores", List.of())));
                done.setTrainSeconds(toDoubleObj(st.get("trainSeconds")));
                Object meta = st.get("featureMeta");
                done.setFeatureMetaJson(meta instanceof Map<?, ?> mm && !mm.isEmpty() ? settings.toJson(meta) : null);
                modelMapper.markTrainingReady(done);
            } else if ("failed".equals(status)) {
                modelMapper.markTrainingFailedWithSeconds(
                    modelId, String.valueOf(st.getOrDefault("error", "학습 실패")), toDoubleObj(st.get("trainSeconds")));
            } else if ("canceled".equals(status)) {
                modelMapper.markTrainingCanceled(modelId);
            }
            return st;
        } catch (ApiException ex) {
            return Map.of("ok", false, "status", "unreachable");
        }
    }

    /** DB에 {@code training} 상태로 남아 있는 모델들을 {@code sensor-ai}와 동기화한다. */
    @Override
    public void syncAllTrainingModels() {
        for (TrainingJobVO row : modelMapper.selectTrainingModels()) {
            long id = row.getId();
            Map<String, Object> st = syncTrainingStatus(id);
            // sensor-ai가 학습 도중 재시작되면 결과가 사라져 unknown이 된다. 접수 직후(아직 POST 응답 전)와 구분하려고
            // 생성 후 일정 시간이 지난 행만 실패로 정리한다. 그대로 두면 training 행 때문에 다음 학습이 계속 409로 막힌다.
            long age = row.getAgeS() == null ? 0 : row.getAgeS();
            if ("unknown".equals(st.get("status")) && age >= UNKNOWN_TRAIN_GRACE_S) {
                modelMapper.markTrainingFailed(id, "AI 서버 재시작으로 학습이 중단되었습니다. 다시 학습하세요.");
                log.warn("Training model {} lost on sensor-ai (status unknown, age {}s): marked failed", id, age);
            }
        }
    }

    /**
     * Spring 기동 시 고아 {@code training} 행 정리 및 {@code sensor-ai} 고아 모델 파일 정리를 수행한다.
     * ({@code sensor-ai}는 DB에 접근하지 않으므로 Spring이 유효 {@code fileKey} 목록을 전달한다.)
     */
    @Override
    public void reconcileOrphansOnStartup() {
        try {
            Map<String, Object> ready = internal.probeReady(true, Duration.ofSeconds(4));
            if (!Boolean.TRUE.equals(ready.get("reachable"))) return;
            Map<String, Object> active = Values.asMap(ready.get("active_train"));
            long activeId = active != null ? Values.toLongOr(active.get("modelId"), -1) : -1;
            for (TrainingJobVO row : modelMapper.selectTrainingModels()) {
                long id = row.getId();
                if (id == activeId) continue;
                Map<String, Object> st = syncTrainingStatus(id);
                if ("unknown".equals(st.get("status"))) {
                    modelMapper.markTrainingFailed(id, "이전 서버 종료로 중단된 학습입니다.");
                }
            }
            List<String> validKeys = modelMapper.listAllModelFileKeys();
            internal.callCompute(
                HttpMethod.POST, "/internal/ai/models/cleanup", Map.of("validFileKeys", validKeys), Duration.ofSeconds(10));
        } catch (Exception ex) {
            log.warn("Startup AI orphan reconciliation skipped: {}", ex.toString());
        }
    }

    /** 지정된 {@code ready} 모델로 단일 초음파 패킷을 수동 추론하고 {@code ai_infer}에 직접 기록한다. */
    @Override
    public InferResponse inferManual(AppUserPrincipal user, AiModelVO model, long packetId) {
        Double threshold = model.getThreshold();

        List<Map<String, Object>> rows = packetMapper.selectPacketsForDsp(List.of(packetId));
        if (rows.isEmpty()) throw ApiException.notFound("패킷을 찾을 수 없습니다: " + packetId);
        Map<String, Object> pkt = rows.get(0);
        String mac = String.valueOf(pkt.get("mac"));

        List<Double> features;
        try {
            features = ModelService.decodeUltraFeatures(pkt.get("sensor_data_hex"));
        } catch (DspError ex) {
            throw ApiException.badRequest(ex.getMessage());
        }

        Map<String, Object> aiRes = internal.callCompute(
            HttpMethod.POST, "/internal/ai/infer", Map.of("fileKey", model.getFileKey(), "features", features), Duration.ofSeconds(60));
        Double score = toDoubleObj(aiRes.get("score"));
        if (score == null) throw ApiException.upstream(HttpStatus.BAD_GATEWAY, "AI 추론 응답에 점수가 없습니다.");
        boolean anomaly = threshold != null && score >= threshold;
        // HOKO 등 채널 묶음 모델은 채널별 설명(detail)을 같이 돌려준다.
        Object detail = null;
        if (aiRes.get("results") instanceof List<?> results && !results.isEmpty() && results.get(0) instanceof Map<?, ?> r0) {
            detail = r0.get("detail");
        }

        AiInferVO row = new AiInferVO();
        row.setDetailJson(detail == null ? null : settings.toJson(detail));
        row.setPacketId(packetId);
        row.setModelId(model.getId());
        row.setModelName(model.getName());
        row.setMac(mac);
        row.setSource("manual");
        row.setScore(score);
        row.setThreshold(threshold);
        row.setAnomaly(anomaly);
        row.setCreatedBy(user.getId());
        modelMapper.insertAiInfer(row);

        InferResponse out = new InferResponse();
        out.setInferId(row.getId());
        out.setModelId(model.getId());
        out.setModelName(model.getName());
        out.setPacketId(packetId);
        out.setMac(mac);
        out.setScore(score);
        out.setThreshold(threshold);
        out.setAnomaly(anomaly);
        out.setDetail(detail);
        return out;
    }

    // ---------------- 학습 취소 ----------------
    @Override
    public OkResponse cancelTraining(long modelId) {
        AiModelVO m = modelMapper.findModelById(modelId);
        String fileKey = m == null || m.getFileKey() == null ? "" : m.getFileKey();
        boolean computeCalled = true;
        try {
            internal.callCompute(
                HttpMethod.POST, "/internal/ai/train/" + modelId + "/cancel",
                Map.of("fileKey", fileKey), Duration.ofSeconds(10));
        } catch (ApiException ex) {
            if (ex.getStatus() != HttpStatus.SERVICE_UNAVAILABLE) throw ex;
            computeCalled = false;
            log.warn("sensor-ai unreachable while canceling model {}: marking canceled in DB", modelId);
        }
        modelMapper.markTrainingCanceled(modelId);
        String status = modelMapper.findModelStatusById(modelId);
        return OkResponse.success().with("modelId", modelId).with("status", status).with("computeNotified", computeCalled);
    }

    // ---------------- 삭제 ----------------
    @Override
    public boolean deleteModel(AiModelVO model) {
        long id = model.getId();
        String fileKey = model.getFileKey();
        int deleted = modelMapper.deleteNonTrainingModel(id);
        if (deleted == 0) {
            String st = modelMapper.findModelStatusById(id);
            if (st == null) throw ApiException.notFound("모델을 찾을 수 없습니다: " + id);
            throw ApiException.conflict("MODEL_TRAINING", "학습 중인 모델은 삭제할 수 없습니다. 먼저 학습을 중지하세요.");
        }
        boolean fileDeleted;
        String fileError = "";
        try {
            Map<String, Object> res = internal.callCompute(
                HttpMethod.DELETE, "/internal/ai/models/" + fileKey, null, Duration.ofSeconds(10));
            fileDeleted = !Boolean.FALSE.equals(res.get("ok"));
            if (!fileDeleted) fileError = Values.str(res.get("error"));
        } catch (ApiException ex) {
            fileDeleted = false;
            fileError = ex.getMessage();
        }
        if (!fileDeleted) {
            log.warn("Model {} row deleted but file cleanup failed: {}", fileKey, fileError);
        }
        return fileDeleted;
    }

    // ---------------- 이름 · 임계치 ----------------
    @Override
    public void renameModel(long id, String name) {
        modelMapper.updateModelName(id, name);
    }

    @Override
    public void changeThreshold(long id, double threshold) {
        modelMapper.updateModelThreshold(id, threshold);
    }

    private static Double toDoubleObj(Object raw) {
        if (raw == null) return null;
        if (raw instanceof Number n) return n.doubleValue();
        try {
            return Double.parseDouble(String.valueOf(raw));
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static int toIntOr(Object raw, int def) {
        if (raw instanceof Number n) return n.intValue();
        return def;
    }
}
