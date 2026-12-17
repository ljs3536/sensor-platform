package com.sensorplatform.service;

import com.sensorplatform.client.InternalApiClient;
import com.sensorplatform.dsp.Decode;
import com.sensorplatform.dsp.DspError;
import com.sensorplatform.error.ApiException;
import com.sensorplatform.mapper.ModelMapper;
import com.sensorplatform.mapper.PacketMapper;
import com.sensorplatform.security.AppUserPrincipal;
import com.sensorplatform.support.Values;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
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

/**
 * 진단모델 학습·추론·삭제·상태 동기화 서비스 (Phase D3/D4: DB 미접근 순수 {@code sensor-ai} 연동).
 * <p>
 * - Spring이 패킷을 DB에서 읽어 Java {@link Decode#decodeUltrasonicHex}로 320빈 특징 배열을 추출해 {@code sensor-ai}에 전달한다.
 * - {@code sensor-ai}는 DB에 접근하지 않고 모델 파일·추론 점수만 반환하며, 모든 DB 기록({@code ai_model}, {@code ai_infer})은 Spring이 담당한다.
 */
@Service
public class ModelService {

    private static final Logger log = LoggerFactory.getLogger(ModelService.class);

    public static final String DEFAULT_FILE_KEY = "default";
    public static final int MIN_TRAIN_PACKETS = 5;
    public static final int MAX_TRAIN_PACKETS = 500;
    /** 학습 접수 후 sensor-ai가 모르는 상태(unknown)를 '유실'로 판정하기까지의 유예(초). */
    static final long UNKNOWN_TRAIN_GRACE_S = 60;

    private final ModelMapper modelMapper;
    private final PacketMapper packetMapper;
    private final TransactionTemplate tx;
    private final AccessControlService access;
    private final InternalApiClient internal;
    private final SettingStore settings;

    public ModelService(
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
    public Map<String, Object> requireModel(AppUserPrincipal user, long id) {
        Map<String, Object> row = modelMapper.findModelById(id);
        if (row == null) throw ApiException.notFound("모델을 찾을 수 없습니다: " + id);
        Map<String, Object> m = new LinkedHashMap<>(row);
        String mac = String.valueOf(m.get("mac"));
        if (!"*".equals(mac)) {
            access.requireMacAccess(user, mac);
        }
        normalizeRow(m);
        return m;
    }

    /** {@code ai_model} 조회 행의 JSON 컬럼({@code params}, {@code trainScores})을 파싱하고 {@code isDefault}를 불리언으로 정규화한다. */
    public void normalizeRow(Map<String, Object> m) {
        settings.parseJsonFields(m, "params", "trainScores", "preprocessConfig", "featureMeta");
        Object d = m.get("isDefault");
        m.put("isDefault", d instanceof Number n ? n.intValue() != 0 : Boolean.TRUE.equals(d));
    }

    /** 모델이 삭제·수정 불가한 시스템 기본 공용 모델인지 판별한다. */
    public static boolean isDefault(Map<String, Object> model) {
        return Boolean.TRUE.equals(model.get("isDefault")) || DEFAULT_FILE_KEY.equals(model.get("fileKey"));
    }

    /** 초음파 320빈 배열을 {@code List<Double>} 특징 벡터로 변환한다. */
    public static List<Double> decodeUltraFeatures(Object sensorDataHex) {
        Decode.Ultra u = Decode.decodeUltrasonicHex(sensorDataHex);
        double[] amp = u.amp();
        List<Double> out = new ArrayList<>(amp.length);
        for (double v : amp) out.add(v);
        return out;
    }

    // ---------------- 학습 시작 ----------------
    /** 초음파 모델 구조: 기존 1D CNN ProtoNet(기본) / HOKO. */
    public static final String ARCH_ULTRA = "ultra_cnn_protonet";
    public static final String ARCH_ULTRA_HOKO = "ultra_hoko";
    public static final List<String> ULTRA_ARCHES = List.of(ARCH_ULTRA, ARCH_ULTRA_HOKO);
    public static final List<String> ULTRA_CHANNELS = List.of("ULTRASONIC");

    public record TrainRequest(String mac, String name, List<Long> packetIds, Map<String, Object> params, String arch) {
        public TrainRequest(String mac, String name, List<Long> packetIds, Map<String, Object> params) {
            this(mac, name, packetIds, params, ARCH_ULTRA);
        }
    }

    /** 초음파 HOKO 전처리 스냅샷(입력은 패킷의 320점 스펙트럼 M 그대로, sensor-ai가 512점으로 보간). */
    public static Map<String, Object> ultraHokoConfig() {
        Map<String, Object> cfg = new LinkedHashMap<>();
        cfg.put("version", 1);
        cfg.put("arch", ARCH_ULTRA_HOKO);
        cfg.put("sensorType", "ULTRASONIC");
        cfg.put("channels", ULTRA_CHANNELS);
        cfg.put("input", "ultrasonic_m320");
        cfg.put("resampleTo", 512);
        cfg.put("summary", "초음파 320점 스펙트럼(M) → 512점 보간 · HOKO");
        return cfg;
    }

    /**
     * 선택된 초음파 패킷을 Java에서 디코딩해 특징 배열을 만든 뒤, {@code ai_model}(status=training)을 DB에 기록하고
     * DB 미접근 {@code sensor-ai}에 비동기 학습을 요청한다.
     */
    public Map<String, Object> startTraining(AppUserPrincipal user, TrainRequest r) {
        List<Map<String, Object>> rows = packetMapper.selectPacketsForDsp(r.packetIds());
        List<List<Double>> features = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            if (!"ULTRASONIC".equalsIgnoreCase(String.valueOf(row.get("sensor_type")))) continue;
            try {
                features.add(decodeUltraFeatures(row.get("sensor_data_hex")));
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
            Map<String, Object> busy = modelMapper.findBusyTrainingModel();
            if (busy != null) {
                throw ApiException.conflict("TRAINING_IN_PROGRESS",
                    "다른 모델이 학습 중입니다: '" + busy.get("name") + "'. 끝나거나 취소한 뒤 다시 시도하세요.");
            }
            if (modelMapper.countModelByName(r.name()) > 0) {
                throw ApiException.conflict("DUPLICATE_NAME", "같은 이름의 모델이 있습니다: " + r.name());
            }
            Map<String, Object> param = new HashMap<>();
            param.put("name", r.name());
            param.put("mac", r.mac());
            param.put("fileKey", fileKey);
            param.put("params", paramsJson);
            param.put("sampleCount", features.size());
            param.put("createdBy", user.getId());
            if (hoko) {
                param.put("modelArch", ARCH_ULTRA_HOKO);
                param.put("modelType", "HOKO");
                param.put("preprocessConfig", settings.toJson(ultraHokoConfig()));
            }
            modelMapper.insertModel(param);
            long id = ((Number) param.get("id")).longValue();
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
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("accepted", true);
        out.put("modelId", modelId);
        out.put("status", "training");
        out.put("packetCount", features.size());
        out.put("arch", hoko ? ARCH_ULTRA_HOKO : ARCH_ULTRA);
        return out;
    }

    // ---------------- 학습 완료/실패 동기화 ----------------
    /** {@code sensor-ai}의 학습 진행/완료 결과를 조회해 DB {@code ai_model}에 반영한다. */
    public Map<String, Object> syncTrainingStatus(long modelId) {
        try {
            Map<String, Object> st = internal.callCompute(
                HttpMethod.GET, "/internal/ai/train/" + modelId, null, Duration.ofSeconds(5));
            String status = String.valueOf(st.getOrDefault("status", "unknown"));
            if ("ready".equals(status)) {
                Map<String, Object> param = new HashMap<>();
                param.put("id", modelId);
                param.put("sampleCount", toIntOr(st.get("sampleCount"), 0));
                param.put("scoreMin", toDoubleObj(st.get("scoreMin")));
                param.put("scoreMax", toDoubleObj(st.get("scoreMax")));
                param.put("scoreMean", toDoubleObj(st.get("scoreMean")));
                param.put("threshold", toDoubleObj(st.get("threshold")));
                param.put("trainScores", settings.toJson(st.getOrDefault("trainScores", List.of())));
                param.put("trainSeconds", toDoubleObj(st.get("trainSeconds")));
                Object meta = st.get("featureMeta");
                param.put("featureMeta", meta instanceof Map<?, ?> mm && !mm.isEmpty() ? settings.toJson(meta) : null);
                modelMapper.markTrainingReady(param);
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
    public void syncAllTrainingModels() {
        List<Map<String, Object>> training = modelMapper.selectTrainingModels();
        for (Map<String, Object> row : training) {
            long id = ((Number) row.get("id")).longValue();
            Map<String, Object> st = syncTrainingStatus(id);
            // sensor-ai가 학습 도중 재시작되면 결과가 사라져 unknown이 된다. 접수 직후(아직 POST 응답 전)와 구분하려고
            // 생성 후 일정 시간이 지난 행만 실패로 정리한다. 그대로 두면 training 행 때문에 다음 학습이 계속 409로 막힌다.
            long age = row.get("ageS") instanceof Number n ? n.longValue() : 0;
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
    public void reconcileOrphansOnStartup() {
        try {
            Map<String, Object> ready = internal.probeReady(true, Duration.ofSeconds(4));
            if (!Boolean.TRUE.equals(ready.get("reachable"))) return;
            Map<String, Object> active = Values.asMap(ready.get("active_train"));
            long activeId = active != null ? Values.toLongOr(active.get("modelId"), -1) : -1;
            for (Map<String, Object> row : modelMapper.selectTrainingModels()) {
                long id = ((Number) row.get("id")).longValue();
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

    // ---------------- 수동 추론 (Java 디코드 → sensor-ai 특징 추론 → Spring DB INSERT) ----------------
    /** 진동(PIEZO·ADXL) 모델 여부. */
    public static boolean isVibration(Map<String, Object> model) {
        return "vibration".equals(model.get("sensorDomain"));
    }

    /** 지정된 {@code ready} 모델로 단일 초음파 패킷을 수동 추론하고 {@code ai_infer}에 직접 기록한다. */
    public Map<String, Object> inferManual(AppUserPrincipal user, Map<String, Object> model, long packetId) {
        long modelId = ((Number) model.get("id")).longValue();
        String fileKey = String.valueOf(model.get("fileKey"));
        String modelName = String.valueOf(model.get("name"));
        Double threshold = toDoubleObj(model.get("threshold"));

        List<Map<String, Object>> rows = packetMapper.selectPacketsForDsp(List.of(packetId));
        if (rows.isEmpty()) throw ApiException.notFound("패킷을 찾을 수 없습니다: " + packetId);
        Map<String, Object> pkt = rows.get(0);
        String mac = String.valueOf(pkt.get("mac"));

        List<Double> features;
        try {
            features = decodeUltraFeatures(pkt.get("sensor_data_hex"));
        } catch (DspError ex) {
            throw ApiException.badRequest(ex.getMessage());
        }

        Map<String, Object> aiRes = internal.callCompute(
            HttpMethod.POST, "/internal/ai/infer", Map.of("fileKey", fileKey, "features", features), Duration.ofSeconds(60));
        Double score = toDoubleObj(aiRes.get("score"));
        if (score == null) throw ApiException.upstream(HttpStatus.BAD_GATEWAY, "AI 추론 응답에 점수가 없습니다.");
        boolean anomaly = threshold != null && score >= threshold;
        // HOKO 등 채널 묶음 모델은 채널별 설명(detail)을 같이 돌려준다.
        Object detail = null;
        if (aiRes.get("results") instanceof List<?> results && !results.isEmpty() && results.get(0) instanceof Map<?, ?> r0) {
            detail = r0.get("detail");
        }

        Map<String, Object> param = new HashMap<>();
        param.put("detailJson", detail == null ? null : settings.toJson(detail));
        param.put("packetId", packetId);
        param.put("modelId", modelId);
        param.put("modelName", modelName);
        param.put("mac", mac);
        param.put("source", "manual");
        param.put("score", score);
        param.put("threshold", threshold);
        param.put("anomaly", anomaly);
        param.put("createdBy", user.getId());
        modelMapper.insertAiInfer(param);
        long inferId = ((Number) param.get("id")).longValue();

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("inferId", inferId);
        out.put("modelId", modelId);
        out.put("modelName", modelName);
        out.put("packetId", packetId);
        out.put("mac", mac);
        out.put("score", score);
        out.put("threshold", threshold);
        out.put("anomaly", anomaly);
        out.put("detail", detail);
        return out;
    }

    // ---------------- 학습 취소 ----------------
    public Map<String, Object> cancelTraining(long modelId) {
        Map<String, Object> m = modelMapper.findModelById(modelId);
        String fileKey = m == null ? "" : String.valueOf(m.getOrDefault("fileKey", ""));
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
        return Map.of("ok", true, "modelId", modelId, "status", status, "computeNotified", computeCalled);
    }

    // ---------------- 삭제 ----------------
    public Map<String, Object> deleteModel(Map<String, Object> model) {
        long id = ((Number) model.get("id")).longValue();
        String fileKey = String.valueOf(model.get("fileKey"));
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
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("id", id);
        out.put("fileDeleted", fileDeleted);
        if (!fileDeleted) out.put("fileWarning", "모델 파일 정리는 AI 서버 재기동 시 자동으로 처리됩니다.");
        return out;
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
