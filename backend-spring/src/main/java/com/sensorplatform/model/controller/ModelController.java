package com.sensorplatform.model.controller;

import com.sensorplatform.analysis.service.DspService;
import com.sensorplatform.analysis.service.PacketAccessService;
import com.sensorplatform.analysis.vo.PacketRefVO;
import com.sensorplatform.common.dto.BaseResponse;
import com.sensorplatform.common.dto.ItemsResponse;
import com.sensorplatform.common.dto.OkResponse;
import com.sensorplatform.common.dto.PageResponse;
import com.sensorplatform.common.error.ApiException;
import com.sensorplatform.common.security.AppUserPrincipal;
import com.sensorplatform.common.support.Values;
import com.sensorplatform.dsp.VibFeatures;
import com.sensorplatform.model.dto.AutoInferRequest;
import com.sensorplatform.model.dto.InferHistoryDeleteRequest;
import com.sensorplatform.model.dto.InferResponse;
import com.sensorplatform.model.dto.ModelInferRequest;
import com.sensorplatform.model.dto.ModelStatusResponse;
import com.sensorplatform.model.dto.ModelTrainRequest;
import com.sensorplatform.model.dto.ModelUpdateRequest;
import com.sensorplatform.model.dto.TrainStartResponse;
import com.sensorplatform.model.dto.TrainStatusResponse;
import com.sensorplatform.model.dto.VibSampleHistoryResponse;
import com.sensorplatform.model.service.ModelQueryService;
import com.sensorplatform.model.service.ModelService;
import com.sensorplatform.model.service.VibModelService;
import com.sensorplatform.model.vo.AiModelVO;
import com.sensorplatform.model.vo.InferHistorySearchVO;
import com.sensorplatform.model.vo.InferHistoryVO;
import com.sensorplatform.model.vo.ModelDetailVO;
import com.sensorplatform.model.vo.ModelListItemVO;
import com.sensorplatform.model.vo.ModelPacketVO;
import com.sensorplatform.model.vo.SampleSearchVO;
import com.sensorplatform.system.service.AuditService;
import com.sensorplatform.user.service.AccessControlService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.http.HttpStatus;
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

/** 진단모델 · 학습 · 추론 테스트 · 추론 이력 API (/api/models, API 명세 1.7). */
@RestController
@RequestMapping("/api/models")
public class ModelController {

    private static final Set<String> ULTRASONIC = Set.of("ULTRASONIC");
    private static final double DEFAULT_LR = 5.0e-05;
    /** HOKO 기본 학습률(ai_server diag_train과 같음). */
    static final double HOKO_DEFAULT_LR = 1e-4;

    private final ModelQueryService query;
    private final ModelService models;
    private final VibModelService vib;
    private final AccessControlService access;
    private final PacketAccessService packets;
    private final AuditService audit;

    public ModelController(ModelQueryService query, ModelService models, VibModelService vib, AccessControlService access,
                           PacketAccessService packets, AuditService audit) {
        this.query = query;
        this.models = models;
        this.vib = vib;
        this.access = access;
        this.packets = packets;
        this.audit = audit;
    }

    // ---------------- 상태 · 전역 자동 추론 ----------------
    /**
     * AI 추론/학습 서버 상태({@code /health/ready}), 전역 자동 추론 스위치, 기본 모델, 진행 중 학습 작업 현황을 조회한다.
     */
    @GetMapping("/status")
    public ModelStatusResponse status() {
        return query.status();
    }

    /** 전역 초음파 자동 AI 추론 활성화 여부({@code app_setting.auto_infer})를 변경한다(ADMIN 전용). */
    @PutMapping("/auto-infer")
    public OkResponse setAutoInfer(
            @AuthenticationPrincipal AppUserPrincipal user,
            @RequestBody AutoInferRequest body,
            HttpServletRequest req) {
        access.requireAdmin(user);
        if (!body.has("enabled")) throw ApiException.badRequest("enabled 값이 필요합니다.");
        boolean enabled = Values.bool(body.getEnabled(), true);
        query.saveAutoInfer(enabled);
        audit.record(user, "AUTO_INFER_TOGGLE", "", Map.of("enabled", enabled), req);
        return OkResponse.success().with("autoInferEnabled", enabled);
    }

    // ---------------- 초음파 패킷 목록 · 단건 ----------------
    /**
     * 학습·수동 추론 대상 초음파 패킷 목록을 조건 필터(기간·분석 여부·이상 여부·점수 범위·학습셋)로 조회한다.
     * <p>
     * {@code ids != 0}이면 페이지네이션 대신 일괄 선택용 {@code [id, receivedAt]} 목록(최대 5,000건)을 반환한다.
     */
    @GetMapping("/packets")
    public BaseResponse listPackets(
            @AuthenticationPrincipal AppUserPrincipal user,
            @RequestParam(defaultValue = "") String mac,
            @RequestParam(defaultValue = "") String start,
            @RequestParam(defaultValue = "") String end,
            @RequestParam(defaultValue = "") String analyzed,
            @RequestParam(defaultValue = "") String anomaly,
            @RequestParam(defaultValue = "") String scoreMin,
            @RequestParam(defaultValue = "") String scoreMax,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "10") int size,
            @RequestParam(defaultValue = "0") long manualModel,
            @RequestParam(defaultValue = "0") long trainOf,
            @RequestParam(defaultValue = "0") int ids,
            @RequestParam(defaultValue = "1") int hideExcluded) {
        String norm = Values.requireMac(mac);
        access.requireMacAccess(user, norm);
        boolean hide = hideExcluded != 0 && trainOf <= 0;  // Phase F: 통계 제외 패킷 숨김(기본, 학습셋 보기는 그대로)
        // trainOf: 그 모델 학습에 쓰인 패킷만(레거시 train_of · model-goto). 모델 접근 권한도 확인한다.
        Long trainFilter = null;
        if (trainOf > 0) {
            models.requireModel(user, trainOf);
            trainFilter = trainOf;
        }

        SampleSearchVO search = sampleSearch(norm, start, end, analyzed, anomaly, trainFilter, hide);
        search.setScoreMin(Values.optDouble(scoreMin, "scoreMin"));
        search.setScoreMax(Values.optDouble(scoreMax, "scoreMax"));
        search.setManualModel(manualModel);
        if (ids != 0) return query.listUltraPacketIds(search);
        return query.listUltraPackets(search, page, Math.max(1, Math.min(100, size)));
    }

    /** 초음파·진동 표본 목록 공통 조회 조건 */
    private static SampleSearchVO sampleSearch(String mac, String start, String end, String analyzed, String anomaly,
                                               Long trainOf, boolean hideExcluded) {
        SampleSearchVO search = new SampleSearchVO();
        search.setMac(mac);
        search.setStartAt(Values.dateParam(start, false, "start"));
        search.setEndAt(Values.dateParam(end, true, "end"));
        search.setAnalyzed(yn(analyzed));
        search.setAnomaly(ynBool(anomaly));
        search.setTrainOf(trainOf);
        search.setHideExcluded(hideExcluded);
        return search;
    }

    /** 단일 초음파 패킷의 스펙트럼/dB 분석 결과({@link DspService})와 모델별 추론 이력을 함께 조회한다. */
    @GetMapping("/packets/{packetId}")
    public Map<String, Object> packetDetail(
            @AuthenticationPrincipal AppUserPrincipal user,
            @PathVariable long packetId) {
        PacketRefVO ref = packets.requirePacket(user, packetId, ULTRASONIC);
        return query.packetDetail(packetId, ref.getMac());
    }

    // ---------------- 모델 목록 · 상세 ----------------
    /** 사용자 권한 스코프 내 진단모델 목록을 조회한다({@code mac} 지정 시 해당 장치 활성 모델 표시 포함). */
    @GetMapping
    public ItemsResponse<ModelListItemVO> listModels(
            @AuthenticationPrincipal AppUserPrincipal user,
            @RequestParam(defaultValue = "") String mac,
            @RequestParam(defaultValue = "ultrasonic") String domain) {
        // 기본은 초음파만(기존 화면 호환). domain=vibration 진동만, domain=all 전체.
        String domainFilter = "all".equals(domain) ? null : ("vibration".equals(domain) ? "vibration" : "ultrasonic");
        String norm = Values.normalizeMac(mac);
        if (!norm.isEmpty()) access.requireMacAccess(user, norm);
        return query.listModels(user, norm, domainFilter);
    }

    /** 단일 진단모델의 상세 정보(정상 점수 분포·학습 패킷 수·적용 장치 목록·추론 통계)를 조회한다. */
    @GetMapping("/{id}")
    public ModelDetailVO modelDetail(
            @AuthenticationPrincipal AppUserPrincipal user,
            @PathVariable long id) {
        return query.modelDetail(user, id);
    }

    /** 특정 진단모델 학습에 투입된 초음파 패킷 목록을 조회한다. */
    @GetMapping("/{id}/packets")
    public ItemsResponse<ModelPacketVO> modelPackets(
            @AuthenticationPrincipal AppUserPrincipal user,
            @PathVariable long id) {
        models.requireModel(user, id);
        return ItemsResponse.of(query.modelPackets(id));
    }

    // ---------------- 학습 ----------------
    /**
     * 선택된 초음파 패킷(5~500건, 단일 MAC)으로 새 CNN 진단모델 비동기 학습을 시작한다(운영자 이상).
     * <p>
     * 패킷 존재·초음파 종류·MAC 권한·하이퍼파라미터 범위를 검증한 뒤 {@link ModelService#startTraining}으로 직렬화 시작한다.
     */
    @PostMapping("/train")
    public ResponseEntity<TrainStartResponse> train(
            @AuthenticationPrincipal AppUserPrincipal user,
            @RequestBody ModelTrainRequest body,
            HttpServletRequest req) {
        access.requireOperatorOrAdmin(user);
        String name = Values.str(body.getName());
        if (name.isEmpty() || name.length() > 60) throw ApiException.badRequest("모델명은 1~60자로 입력하세요.");
        String mac = Values.requireMac(body.getMac());
        access.requireMacAccess(user, mac);
        String sensorType = Values.str(body.getSensorType()).toUpperCase(java.util.Locale.ROOT);
        if (sensorType.equals("PIEZO") || sensorType.equals("ADXL")) {
            return trainVibration(user, body, name, mac, sensorType, req);
        }
        List<Long> ids = Values.longList(body.getPacketIds(), "packetIds");
        if (ids.size() < ModelService.MIN_TRAIN_PACKETS || ids.size() > ModelService.MAX_TRAIN_PACKETS) {
            throw ApiException.badRequest("학습 데이터는 " + ModelService.MIN_TRAIN_PACKETS + "~" + ModelService.MAX_TRAIN_PACKETS
                + "건이어야 합니다(현재 " + ids.size() + "건).");
        }
        List<PacketRefVO> refs = packets.requirePackets(user, ids, ULTRASONIC, ModelService.MAX_TRAIN_PACKETS);
        List<Long> other = refs.stream().filter(r -> !r.getMac().equals(mac)).map(PacketRefVO::getId).limit(5).toList();
        if (!other.isEmpty()) throw ApiException.badRequest("다른 센서의 데이터가 섞여 있습니다(패킷 " + other + ").");

        boolean hoko = isHoko(body);
        Map<String, Object> params = trainParams(body, hoko);

        TrainStartResponse res = models.startTraining(user, new ModelService.TrainRequest(mac, name, ids, params,
            hoko ? ModelService.ARCH_ULTRA_HOKO : ModelService.ARCH_ULTRA));
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("modelId", res.getModelId());
        detail.put("name", name);
        detail.put("packetCount", ids.size());
        detail.put("arch", res.getArch());
        detail.put("params", params);
        audit.record(user, "MODEL_TRAIN", mac, detail, req);
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(res);
    }

    /**
     * 학습 알고리즘 선택: {@code algorithm}이 {@code hoko}면 HOKO, 없거나 {@code protonet}이면 기존 ProtoNet.
     */
    static boolean isHoko(ModelTrainRequest body) {
        String a = Values.str(body.getAlgorithm()).toLowerCase(java.util.Locale.ROOT);
        if (a.isEmpty() || a.equals("protonet")) return false;
        if (a.equals("hoko")) return true;
        throw ApiException.badRequest("algorithm은 protonet 또는 hoko입니다.");
    }

    /** 학습 하이퍼파라미터 검증(초음파·진동 공통). {@code params} 객체가 없으면 본문 최상위 값을 쓴다. */
    private static Map<String, Object> trainParams(ModelTrainRequest body, boolean hoko) {
        Map<String, Object> src = Values.asMap(body.getParams());
        if (src == null) {
            src = new LinkedHashMap<>();
            src.put("lr", body.getLr());
            src.put("support", body.getSupport());
            src.put("query", body.getQuery());
            src.put("filters", body.getFilters());
            src.put("epochs", body.getEpochs());
            src.put("batchSize", body.getBatchSize());
        }
        Double lr = Values.optDouble(src.get("lr"), "lr");
        double lrVal = lr == null ? (hoko ? HOKO_DEFAULT_LR : DEFAULT_LR) : lr;
        if (!(lrVal > 0 && lrVal < 1)) throw ApiException.badRequest("학습률(lr)은 0과 1 사이여야 합니다.");
        Map<String, Object> params = new LinkedHashMap<>();
        if (hoko) {
            params.put("model_type", "HOKO");
            params.put("lr", lrVal);
            params.put("epochs", Values.intInRange(src.get("epochs"), "epochs", 20, 1, 1000));
            params.put("batchSize", Values.intInRange(src.get("batchSize"), "batchSize", 4, 1, 64));
            return params;
        }
        params.put("model_type", "CNN");
        params.put("lr", lrVal);
        params.put("support", Values.intInRange(src.get("support"), "support", 5, 1, 100));
        params.put("query", Values.intInRange(src.get("query"), "query", 8, 1, 100));
        params.put("filters", Values.intInRange(src.get("filters"), "filters", 20, 1, 256));
        params.put("epochs", Values.intInRange(src.get("epochs"), "epochs", 20, 1, 1000));
        return params;
    }

    /** 진동(PIEZO 패킷 / ADXL 세트) 모델 학습 시작. 표본 수 5~500. */
    private ResponseEntity<TrainStartResponse> trainVibration(AppUserPrincipal user, ModelTrainRequest body, String name,
                                                               String mac, String sensorType, HttpServletRequest req) {
        List<Long> ids = List.of();
        List<String> setKeys = List.of();
        int count;
        if (sensorType.equals("ADXL")) {
            setKeys = stringList(body.getSetKeys(), "setKeys");
            count = setKeys.size();
        } else {
            ids = Values.longList(body.getPacketIds(), "packetIds");
            count = ids.size();
        }
        if (count < ModelService.MIN_TRAIN_PACKETS || count > ModelService.MAX_TRAIN_PACKETS) {
            throw ApiException.badRequest("학습 데이터는 " + ModelService.MIN_TRAIN_PACKETS + "~" + ModelService.MAX_TRAIN_PACKETS
                + (sensorType.equals("ADXL") ? "세트" : "건") + "이어야 합니다(현재 " + count + ").");
        }
        if (!ids.isEmpty()) {
            List<PacketRefVO> refs = packets.requirePackets(user, ids, Set.of("PIEZO"), ModelService.MAX_TRAIN_PACKETS);
            List<Long> other = refs.stream().filter(r -> !r.getMac().equals(mac)).map(PacketRefVO::getId).limit(5).toList();
            if (!other.isEmpty()) throw ApiException.badRequest("다른 센서의 데이터가 섞여 있습니다(패킷 " + other + ").");
        }
        boolean hoko = isHoko(body);
        Map<String, Object> params = trainParams(body, hoko);
        TrainStartResponse res = vib.startTraining(user, new VibModelService.TrainRequest(mac, name, sensorType, ids, setKeys, params,
            hoko ? VibFeatures.ARCH_HOKO : VibFeatures.ARCH));
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("modelId", res.getModelId());
        detail.put("name", name);
        detail.put("sensorType", sensorType);
        detail.put("arch", res.getArch());
        detail.put("sampleCount", res.getPacketCount());
        detail.put("params", params);
        audit.record(user, "MODEL_TRAIN", mac, detail, req);
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(res);
    }

    private static List<String> stringList(Object v, String name) {
        java.util.LinkedHashSet<String> out = new java.util.LinkedHashSet<>();
        if (v instanceof java.util.Collection<?> list) {
            for (Object item : list) {
                String sv = Values.str(item);
                if (sv.length() > 80) throw ApiException.badRequest(name + " 값이 너무 깁니다.");
                if (!sv.isEmpty()) out.add(sv);
            }
        } else if (v != null && !Values.str(v).isEmpty()) {
            throw ApiException.badRequest(name + "는 배열이어야 합니다.");
        }
        return new ArrayList<>(out);
    }

    /** 특정 모델의 학습 진행 상태·소요 시간·{@code sensor-ai} 실행 여부를 폴링 조회한다(운영자 이상). */
    @GetMapping("/train/{id}")
    public TrainStatusResponse trainStatus(
            @AuthenticationPrincipal AppUserPrincipal user,
            @PathVariable long id) {
        access.requireOperatorOrAdmin(user);
        return query.trainStatus(user, id);
    }

    /** 진행 중인({@code training}) 진단모델 학습을 취소하고 감사 로그를 남긴다(운영자 이상). */
    @PostMapping("/train/{id}/cancel")
    public OkResponse cancelTrain(
            @AuthenticationPrincipal AppUserPrincipal user,
            @PathVariable long id,
            HttpServletRequest req) {
        access.requireOperatorOrAdmin(user);
        AiModelVO m = models.requireModel(user, id);
        if (!"training".equals(m.getStatus())) {
            throw ApiException.conflict("NOT_TRAINING", "학습 중인 모델이 아닙니다(현재 상태: " + m.getStatus() + ").");
        }
        OkResponse res = models.cancelTraining(id);
        audit.record(user, "MODEL_TRAIN_CANCEL", macOf(m), Map.of("modelId", id), req);
        return res;
    }

    // ---------------- 이름 · 임계치 · 삭제 ----------------
    /** 사용자 학습 모델의 이름을 변경한다(기본 모델 불가, 운영자 이상). */
    @PatchMapping("/{id}/name")
    public OkResponse rename(
            @AuthenticationPrincipal AppUserPrincipal user,
            @PathVariable long id,
            @RequestBody ModelUpdateRequest body,
            HttpServletRequest req) {
        access.requireOperatorOrAdmin(user);
        AiModelVO m = models.requireModel(user, id);
        if (ModelService.isDefault(m)) throw ApiException.badRequest("기본 모델의 이름은 바꿀 수 없습니다.");
        String name = Values.str(body.getName());
        if (name.isEmpty() || name.length() > 60) throw ApiException.badRequest("모델명은 1~60자로 입력하세요.");
        models.renameModel(id, name);
        audit.record(user, "MODEL_RENAME", macOf(m), Map.of("modelId", id, "from", String.valueOf(m.getName()), "to", name), req);
        return OkResponse.success().with("id", id).with("name", name);
    }

    /** 진단모델의 이상 판정 임계값({@code threshold})을 조정한다(기본 모델은 ADMIN 전용, 학습 중 불가). */
    @PatchMapping("/{id}/threshold")
    public OkResponse threshold(
            @AuthenticationPrincipal AppUserPrincipal user,
            @PathVariable long id,
            @RequestBody ModelUpdateRequest body,
            HttpServletRequest req) {
        access.requireOperatorOrAdmin(user);
        AiModelVO m = models.requireModel(user, id);
        if (ModelService.isDefault(m)) access.requireAdmin(user);
        Double th = Values.optDouble(body.getThreshold(), "threshold");
        if (th == null || th <= 0) throw ApiException.badRequest("임계치는 0보다 커야 합니다.");
        if ("training".equals(m.getStatus())) {
            throw ApiException.conflict("MODEL_TRAINING", "학습 중인 모델의 임계치는 바꿀 수 없습니다(학습 완료 시 덮어씀).");
        }
        models.changeThreshold(id, th);
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("modelId", id);
        detail.put("from", m.getThreshold());
        detail.put("to", th);
        audit.record(user, "MODEL_THRESHOLD", macOf(m), detail, req);
        return OkResponse.success().with("id", id).with("threshold", th);
    }

    /** 학습 중이 아닌 사용자 정의 진단모델을 DB와 {@code sensor-ai} 모델 저장소에서 삭제한다(운영자 이상). */
    @DeleteMapping("/{id}")
    public OkResponse delete(
            @AuthenticationPrincipal AppUserPrincipal user,
            @PathVariable long id,
            HttpServletRequest req) {
        access.requireOperatorOrAdmin(user);
        AiModelVO m = models.requireModel(user, id);
        if (ModelService.isDefault(m)) throw ApiException.badRequest("기본 모델은 삭제할 수 없습니다.");
        if ("training".equals(m.getStatus())) {
            throw ApiException.conflict("MODEL_TRAINING", "학습 중인 모델은 삭제할 수 없습니다. 먼저 학습을 중지하세요.");
        }
        boolean fileDeleted = models.deleteModel(m);
        audit.record(user, "MODEL_DELETE", macOf(m),
            Map.of("modelId", id, "name", String.valueOf(m.getName()), "fileDeleted", fileDeleted), req);
        OkResponse out = OkResponse.success().with("id", id).with("fileDeleted", fileDeleted);
        return fileDeleted ? out : out.with("fileWarning", "모델 파일 정리는 AI 서버 재기동 시 자동으로 처리됩니다.");
    }

    // ---------------- 수동 추론 · 이력 ----------------
    /** 지정된 {@code ready} 모델로 단일 초음파 패킷을 {@code sensor-ai}에 수동 추론 요청한다(운영자 이상). */
    @PostMapping("/infer")
    public InferResponse infer(
            @AuthenticationPrincipal AppUserPrincipal user,
            @RequestBody ModelInferRequest body) {
        access.requireOperatorOrAdmin(user);
        long modelId = Values.reqLong(body.getModelId(), "modelId");
        AiModelVO m = models.requireModel(user, modelId);
        if (!"ready".equals(m.getStatus())) {
            throw ApiException.badRequest("학습이 완료(ready)된 모델만 추론할 수 있습니다(현재: " + m.getStatus() + ").");
        }
        if (ModelService.isVibration(m)) {
            String sensorType = VibModelService.normType(m.getSensorType());
            if (sensorType.equals("ADXL")) {
                String mac = Values.requireMac(body.getMac());
                access.requireMacAccess(user, mac);
                String setKey = Values.str(body.getSetKey());
                if (setKey.isEmpty()) throw ApiException.badRequest("ADXL 모델은 setKey가 필요합니다.");
                return vib.inferManual(user, m, mac, null, setKey);
            }
            long pid = Values.reqLong(body.getPacketId(), "packetId");
            PacketRefVO ref = packets.requirePacket(user, pid, Set.of("PIEZO"));
            return vib.inferManual(user, m, ref.getMac(), pid, null);
        }
        long packetId = Values.reqLong(body.getPacketId(), "packetId");
        packets.requirePacket(user, packetId, ULTRASONIC);
        return models.inferManual(user, m, packetId);
    }

    /** 자동/수동 추론 이력({@code ai_infer})을 모델·MAC·소스·기간·이상 여부 필터로 페이징 조회한다. */
    @GetMapping("/history")
    public PageResponse<InferHistoryVO> history(
            @AuthenticationPrincipal AppUserPrincipal user,
            @RequestParam(defaultValue = "0") long modelId,
            @RequestParam(defaultValue = "") String mac,
            @RequestParam(defaultValue = "") String source,
            @RequestParam(defaultValue = "") String start,
            @RequestParam(defaultValue = "") String end,
            @RequestParam(defaultValue = "") String anomaly,
            @RequestParam(defaultValue = "") String domain,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "50") int size) {
        String domainFilter = ("ultrasonic".equals(domain) || "vibration".equals(domain)) ? domain : null;
        String norm = Values.normalizeMac(mac);
        Set<String> allowed = Set.of();
        if (!norm.isEmpty()) {
            access.requireMacAccess(user, norm);
        } else if (!user.isAdmin()) {
            allowed = access.allowedMacs(user);
            if (allowed.isEmpty()) {
                PageResponse<InferHistoryVO> empty = PageResponse.of(0, 1, 1);
                empty.setSize(size);
                return empty;
            }
        }
        InferHistorySearchVO search = new InferHistorySearchVO();
        search.setMac(norm);
        search.setIsAdmin(user.isAdmin());
        search.setAllowedMacs(allowed);
        search.setModelId(modelId);
        search.setDomain(domainFilter);
        search.setSource("auto".equals(source) || "manual".equals(source) ? source : null);
        search.setStartAt(Values.dateParam(start, false, "start"));
        search.setEndAt(Values.dateParam(end, true, "end"));
        search.setAnomaly(ynBool(anomaly));
        return query.listInferHistory(search, page, Math.max(1, Math.min(200, size)));
    }

    /** 수동(source='manual') 테스트 이력만 삭제. {ids[]} 또는 {mac, modelId?, domain?, all:true}. 비관리자는 할당 MAC 이력만. */
    @PostMapping("/history/delete")
    public OkResponse deleteHistory(
            @AuthenticationPrincipal AppUserPrincipal user,
            @RequestBody InferHistoryDeleteRequest body,
            HttpServletRequest req) {
        access.requireOperatorOrAdmin(user);
        List<Long> ids = Values.longList(body.getIds(), "ids");
        boolean all = Values.bool(body.getAll(), false);
        String mac = Values.normalizeMac(Values.str(body.getMac()));
        if (!ids.isEmpty()) {
            if (ids.size() > 1000) throw ApiException.badRequest("ids는 한 번에 최대 1000건입니다.");
        } else if (!all) {
            throw ApiException.badRequest("삭제할 ids 또는 all=true가 필요합니다.");
        }
        if (!mac.isEmpty()) {
            access.requireMacAccess(user, mac);
        } else if (all && !user.isAdmin()) {
            throw ApiException.badRequest("전체 삭제는 mac을 지정해야 합니다.");
        }
        Long modelId = Values.optLong(body.getModelId(), "modelId");
        String domain = Values.str(body.getDomain()).trim();
        if (!domain.isEmpty() && !"ultrasonic".equals(domain) && !"vibration".equals(domain)) {
            throw ApiException.badRequest("domain은 ultrasonic 또는 vibration이어야 합니다.");
        }
        Set<String> allowed = Set.of();
        if (!user.isAdmin()) {
            allowed = access.allowedMacs(user);
            if (allowed.isEmpty()) return OkResponse.success().with("deleted", 0);
        }
        int deleted = query.deleteManualHistory(ids, mac, modelId, domain, user.isAdmin(), allowed);
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("deleted", deleted);
        detail.put("ids", ids.size() > 50 ? ids.subList(0, 50) : ids);
        detail.put("all", all);
        detail.put("modelId", modelId);
        if (!domain.isEmpty()) detail.put("domain", domain);
        audit.record(user, "INFER_HISTORY_DELETE", mac, detail, req);
        return OkResponse.success().with("deleted", deleted);
    }

    // ---------------- Phase E 진동 AI ----------------
    /**
     * 진동 학습·추론 대상 표본 목록. PIEZO는 패킷 1건, ADXL은 X·Y·Z가 모두 모인 세트 1개가 1행이다.
     * {@code ids != 0}이면 일괄 선택용 {@code [key, receivedAt]} 목록(최대 5,000건)을 돌려준다.
     */
    @GetMapping("/vib-samples")
    public BaseResponse listVibSamples(
            @AuthenticationPrincipal AppUserPrincipal user,
            @RequestParam(defaultValue = "") String mac,
            @RequestParam(defaultValue = "ADXL") String sensorType,
            @RequestParam(defaultValue = "") String start,
            @RequestParam(defaultValue = "") String end,
            @RequestParam(defaultValue = "") String analyzed,
            @RequestParam(defaultValue = "") String anomaly,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "10") int size,
            @RequestParam(defaultValue = "0") long manualModel,
            @RequestParam(defaultValue = "0") long trainOf,
            @RequestParam(defaultValue = "0") int ids,
            @RequestParam(defaultValue = "1") int hideExcluded) {
        String norm = Values.requireMac(mac);
        access.requireMacAccess(user, norm);
        boolean hide = hideExcluded != 0 && trainOf <= 0;  // Phase F: 통계 제외 표본 숨김(기본, 학습셋 보기는 그대로)
        String type = VibModelService.normType(sensorType);
        Long trainFilter = null;
        if (trainOf > 0) {
            models.requireModel(user, trainOf);
            trainFilter = trainOf;
        }
        SampleSearchVO search = sampleSearch(norm, start, end, analyzed, anomaly, trainFilter, hide);
        search.setSensorType(type);
        if (ids != 0) return query.listVibSampleIds(search);
        search.setManualModel(manualModel);
        return query.listVibSamples(search, page, Math.max(1, Math.min(100, size)));
    }

    /** 진동 표본 1건의 추론 이력(PIEZO packetId / ADXL setKey). */
    @GetMapping("/vib-samples/history")
    public VibSampleHistoryResponse vibSampleHistory(
            @AuthenticationPrincipal AppUserPrincipal user,
            @RequestParam(defaultValue = "") String mac,
            @RequestParam(defaultValue = "0") long packetId,
            @RequestParam(defaultValue = "") String setKey) {
        String norm;
        if (!setKey.isEmpty()) {
            norm = Values.requireMac(mac);
            access.requireMacAccess(user, norm);
        } else {
            norm = packets.requirePacket(user, packetId, Set.of("PIEZO")).getMac();
        }
        VibSampleHistoryResponse out = new VibSampleHistoryResponse();
        out.setMac(norm);
        out.setRows(query.vibSampleHistory(norm, setKey.isEmpty() ? packetId : null, setKey.isEmpty() ? null : setKey));
        return out;
    }

    /** 진동 자동 추론·이중 알람 설정 조회. */
    @GetMapping("/vib-settings")
    public VibModelService.VibSettings vibSettings() {
        return vib.vibSettings();
    }

    /** 진동 자동 추론·이중 알람 설정 변경(ADMIN). minSrssMmS=0이면 유휴 판정을 끈다. */
    @PutMapping("/vib-settings")
    public VibModelService.VibSettings putVibSettings(
            @AuthenticationPrincipal AppUserPrincipal user,
            @RequestBody AutoInferRequest body,
            HttpServletRequest req) {
        access.requireAdmin(user);
        Map<String, Object> merged = body.mergeInto(vib.vibSettings().toMap());
        Double min = Values.optDouble(merged.get("minSrssMmS"), "minSrssMmS");
        if (min == null || min < 0 || min > 100) throw ApiException.badRequest("minSrssMmS는 0~100 mm/s 입니다.");
        Double grace = Values.optDouble(merged.get("incompleteGraceS"), "incompleteGraceS");
        if (grace == null || grace < 0 || grace > 3600) throw ApiException.badRequest("incompleteGraceS는 0~3600초 입니다.");
        Values.intInRange(merged.get("alarmStreak"), "alarmStreak", VibModelService.DEFAULT_ALARM_STREAK, 1, 20);
        VibModelService.VibSettings next = VibModelService.VibSettings.of(merged);
        vib.saveVibSettings(next);
        audit.record(user, "VIB_AUTO_INFER_SETTINGS", "", next.toMap(), req);
        return next;
    }

    /** 감사 로그의 {@code target_mac} 기록용: 공용 모델({@code *})은 빈 문자열로 정규화한다. */
    private static String macOf(AiModelVO m) {
        return "*".equals(m.getMac()) ? "" : m.getMac();
    }

    /** Y/N 필터(그 외 NULL = 전체) */
    private static String yn(String v) {
        return "Y".equalsIgnoreCase(v) ? "Y" : ("N".equalsIgnoreCase(v) ? "N" : null);
    }

    /** Y/N 필터를 불리언으로(그 외 NULL = 전체) */
    private static Boolean ynBool(String v) {
        String f = yn(v);
        return f == null ? null : "Y".equals(f);
    }
}
