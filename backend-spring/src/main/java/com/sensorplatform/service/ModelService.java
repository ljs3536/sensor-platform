package com.sensorplatform.service;

import com.sensorplatform.client.InternalApiClient;
import com.sensorplatform.error.ApiException;
import com.sensorplatform.mapper.ModelMapper;
import com.sensorplatform.security.AppUserPrincipal;
import com.sensorplatform.support.Values;
import java.time.Duration;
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

/** 진단모델 학습·삭제·권한 공통 로직 (API 명세 1.7, DDL 규칙 6·9). */
@Service
public class ModelService {

    private static final Logger log = LoggerFactory.getLogger(ModelService.class);

    public static final String DEFAULT_FILE_KEY = "default";
    public static final int MIN_TRAIN_PACKETS = 5;
    public static final int MAX_TRAIN_PACKETS = 500;

    private final ModelMapper modelMapper;
    private final TransactionTemplate tx;
    private final AccessControlService access;
    private final InternalApiClient internal;
    private final SettingStore settings;

    /**
     * 진단모델 서비스를 초기화한다.
     *
     * @param modelMapper {@code ai_model}/{@code ai_model_packet} MyBatis 매퍼
     * @param tx          동시 학습 직렬화용 트랜잭션 템플릿
     * @param access      MAC 권한 검증 서비스
     * @param internal    Compute-AI 내부 API 클라이언트
     * @param settings    JSON 직렬화/파싱 헬퍼
     */
    public ModelService(
            ModelMapper modelMapper,
            TransactionTemplate tx,
            AccessControlService access,
            InternalApiClient internal,
            SettingStore settings) {
        this.modelMapper = modelMapper;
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
        settings.parseJsonFields(m, "params", "trainScores");
        Object d = m.get("isDefault");
        m.put("isDefault", d instanceof Number n ? n.intValue() != 0 : Boolean.TRUE.equals(d));
    }

    /** 모델이 삭제·수정 불가한 시스템 기본 공용 모델인지 판별한다. */
    public static boolean isDefault(Map<String, Object> model) {
        return Boolean.TRUE.equals(model.get("isDefault")) || DEFAULT_FILE_KEY.equals(model.get("fileKey"));
    }

    // ---------------- 학습 시작 ----------------
    /** 진단모델 학습 시작 요청 파라미터 묶음 레코드. */
    public record TrainRequest(String mac, String name, List<Long> packetIds, Map<String, Object> params) {}

    /**
     * ai_model(status=training, file_key=m_<uuid32>) + ai_model_packet INSERT 후 compute-ai에 비동기 학습 위임.
     *
     * 동시 학습 1건 제한은 DB에서 직렬화한다: 기본 모델 행을 SELECT ... FOR UPDATE로 잠근 트랜잭션 안에서
     * training 행 유무를 확인하고 INSERT한다. Spring Pod가 여러 개여도 동시에 두 학습이 시작되지 않는다.
     */
    public Map<String, Object> startTraining(AppUserPrincipal user, TrainRequest r) {
        String fileKey = "m_" + UUID.randomUUID().toString().replace("-", "").toLowerCase();
        String paramsJson = settings.toJson(r.params());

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
            param.put("sampleCount", r.packetIds().size());
            param.put("createdBy", user.getId());
            modelMapper.insertModel(param);
            long id = ((Number) param.get("id")).longValue();
            modelMapper.insertModelPackets(id, r.packetIds());
            return id;
        });

        Map<String, Object> reqBody = new LinkedHashMap<>();
        reqBody.put("modelId", modelId);
        reqBody.put("packetIds", r.packetIds());
        reqBody.put("params", r.params());
        try {
            internal.callCompute(HttpMethod.POST, "/internal/ai/train", reqBody, Duration.ofSeconds(5));
        } catch (ApiException ex) {
            // 큐 등록 실패: training 행을 남기면 다음 학습이 계속 409로 막히므로 즉시 failed로 바꾼다.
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
        out.put("packetCount", r.packetIds().size());
        return out;
    }

    // ---------------- 학습 취소 ----------------
    /**
     * 진행 중인 모델 학습을 취소한다.
     * <p>
     * Compute-AI에 취소 신호를 보낸 뒤 DB 상태를 {@code canceled}로 갱신한다.
     * Compute-AI가 일시 중단(503) 상태여도 DB 상태는 정상적으로 {@code canceled}로 정리한다.
     *
     * @param modelId 취소할 모델 ID
     * @return 취소 결과 및 Compute-AI 통지 여부
     */
    public Map<String, Object> cancelTraining(long modelId) {
        boolean computeCalled = true;
        try {
            internal.callCompute(HttpMethod.POST, "/internal/ai/train/" + modelId + "/cancel", Map.of(), Duration.ofSeconds(10));
        } catch (ApiException ex) {
            if (ex.getStatus() != HttpStatus.SERVICE_UNAVAILABLE) throw ex;
            // compute-ai가 내려가 있으면 학습도 진행 중일 수 없다. 남은 파일은 compute-ai 기동 시 고아 정리가 지운다.
            computeCalled = false;
            log.warn("compute-ai unreachable while canceling model {}: marking canceled in DB", modelId);
        }
        modelMapper.markTrainingCanceled(modelId);
        String status = modelMapper.findModelStatusById(modelId);
        return Map.of("ok", true, "modelId", modelId, "status", status, "computeNotified", computeCalled);
    }

    // ---------------- 삭제 (DB 먼저, 파일은 compute-ai 위임) ----------------
    /**
     * 학습 중이 아닌 진단모델을 DB에서 삭제하고 Compute-AI에 가중치 파일 정리를 위임한다.
     * <p>
     * 삭제 경쟁 상태를 막기 위해 조건부 DELETE({@code status <> 'training'})를 사용하며,
     * Compute-AI 파일 삭제가 실패해도 DB 삭제는 유지하고 재기동 시 고아 파일 정리에 위임한다.
     *
     * @param model 삭제 대상 모델 메타데이터 맵
     * @return 삭제 결과 및 파일 정리 상태
     */
    public Map<String, Object> deleteModel(Map<String, Object> model) {
        long id = ((Number) model.get("id")).longValue();
        String fileKey = String.valueOf(model.get("fileKey"));
        // 조회 이후 학습이 시작됐을 수 있으므로 조건부 DELETE로 training 행은 지우지 않는다.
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
            log.warn("Model {} row deleted but file cleanup failed (compute-ai will remove orphan on startup): {}", fileKey, fileError);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("id", id);
        out.put("fileDeleted", fileDeleted);
        if (!fileDeleted) out.put("fileWarning", "모델 파일 정리는 AI 서버 재기동 시 자동으로 처리됩니다.");
        return out;
    }
}
