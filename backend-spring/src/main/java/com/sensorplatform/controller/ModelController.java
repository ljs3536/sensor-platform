package com.sensorplatform.controller;

import com.sensorplatform.client.InternalApiClient;
import com.sensorplatform.dsp.VibFeatures;
import com.sensorplatform.error.ApiException;
import com.sensorplatform.mapper.DeviceMapper;
import com.sensorplatform.mapper.ModelMapper;
import com.sensorplatform.security.AppUserPrincipal;
import com.sensorplatform.service.AccessControlService;
import com.sensorplatform.service.AuditService;
import com.sensorplatform.service.DspService;
import com.sensorplatform.service.ModelService;
import com.sensorplatform.service.PacketAccessService;
import com.sensorplatform.service.SettingStore;
import com.sensorplatform.service.VibModelService;
import com.sensorplatform.support.Values;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.http.HttpMethod;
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
    private static final int IDS_LIMIT = 5000;
    private static final double DEFAULT_LR = 5.0e-05;

    private final ModelMapper modelMapper;
    private final DeviceMapper deviceMapper;
    private final AccessControlService access;
    private final PacketAccessService packets;
    private final ModelService models;
    private final InternalApiClient internal;
    private final DspService dsp;
    private final SettingStore settings;
    private final AuditService audit;
    private final VibModelService vib;

    public ModelController(
            ModelMapper modelMapper,
            DeviceMapper deviceMapper,
            AccessControlService access,
            PacketAccessService packets,
            ModelService models,
            InternalApiClient internal,
            DspService dsp,
            SettingStore settings,
            AuditService audit,
            VibModelService vib) {
        this.modelMapper = modelMapper;
        this.deviceMapper = deviceMapper;
        this.access = access;
        this.packets = packets;
        this.models = models;
        this.internal = internal;
        this.dsp = dsp;
        this.settings = settings;
        this.audit = audit;
        this.vib = vib;
    }

    // ---------------- 상태 · 전역 자동 추론 ----------------
    /**
     * AI 추론/학습 서버 상태({@code /health/ready}), 전역 자동 추론 스위치, 기본 모델, 진행 중 학습 작업 현황을 조회한다.
     */
    @GetMapping("/status")
    public Map<String, Object> status() {
        Map<String, Object> ready = internal.probeReady(true, Duration.ofSeconds(4));
        Map<String, Object> autoInfer = settings.getMap("auto_infer");
        Map<String, Object> def = modelMapper.findDefaultModel();
        if (def != null) models.normalizeRow(def);
        Map<String, Object> training = modelMapper.findLatestTrainingModel();
        if (training != null) {
            long tid = Values.toLongOr(training.get("id"), -1);
            if (tid > 0) {
                models.syncTrainingStatus(tid);
                training = modelMapper.findLatestTrainingModel();
            }
        }

        Map<String, Object> job = null;
        if (training != null) {
            job = new LinkedHashMap<>(training);
            Map<String, Object> active = Values.asMap(ready.get("active_train"));
            if (active != null && Values.toLongOr(active.get("modelId"), -1) == Values.toLongOr(job.get("id"), -2)) {
                job.put("elapsedSeconds", active.get("elapsedSeconds"));
                job.put("running", true);
            } else {
                job.put("running", Boolean.TRUE.equals(ready.get("reachable")) ? Boolean.FALSE : null);
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("aiServer", Map.of(
            "ok", Boolean.TRUE.equals(ready.get("ok")),
            "reachable", Boolean.TRUE.equals(ready.get("reachable")),
            "role", ready.getOrDefault("role", ""),
            "inferWorkers", ready.getOrDefault("infer_workers", Map.of()),
            "trainWorkers", ready.getOrDefault("train_workers", Map.of())
        ));
        out.put("autoInferEnabled", autoInfer == null || Values.bool(autoInfer.get("enabled"), true));
        out.put("vibAutoInfer", vib.vibSettings().toMap());
        out.put("defaultModel", def);
        out.put("job", job);
        out.put("limits", Map.of("minTrainPackets", ModelService.MIN_TRAIN_PACKETS, "maxTrainPackets", ModelService.MAX_TRAIN_PACKETS));
        return out;
    }

    /** 전역 초음파 자동 AI 추론 활성화 여부({@code app_setting.auto_infer})를 변경한다(ADMIN 전용). */
    @PutMapping("/auto-infer")
    public Map<String, Object> setAutoInfer(
            @AuthenticationPrincipal AppUserPrincipal user,
            @RequestBody Map<String, Object> body,
            HttpServletRequest req) {
        access.requireAdmin(user);
        if (!body.containsKey("enabled")) throw ApiException.badRequest("enabled 값이 필요합니다.");
        boolean enabled = Values.bool(body.get("enabled"), true);
        settings.put("auto_infer", Map.of("enabled", enabled));
        audit.record(user, "AUTO_INFER_TOGGLE", "", Map.of("enabled", enabled), req);
        return Map.of("ok", true, "autoInferEnabled", enabled);
    }

    // ---------------- 초음파 패킷 목록 · 단건 ----------------
    /**
     * 학습·수동 추론 대상 초음파 패킷 목록을 조건 필터(기간·분석 여부·이상 여부·점수 범위·학습셋)로 조회한다.
     * <p>
     * {@code ids != 0}이면 페이지네이션 대신 일괄 선택용 {@code [id, receivedAt]} 목록(최대 5,000건)을 반환한다.
     */
    @GetMapping("/packets")
    public Map<String, Object> listPackets(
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

        String s = Values.dateParam(start, false, "start");
        String e = Values.dateParam(end, true, "end");
        String analyzedFlag = "Y".equalsIgnoreCase(analyzed) ? "Y" : ("N".equalsIgnoreCase(analyzed) ? "N" : null);
        Boolean anomalyFlag = "Y".equalsIgnoreCase(anomaly) ? Boolean.TRUE
            : ("N".equalsIgnoreCase(anomaly) ? Boolean.FALSE : null);
        Double smin = Values.optDouble(scoreMin, "scoreMin");
        Double smax = Values.optDouble(scoreMax, "scoreMax");

        long totalVal = modelMapper.countUltraPackets(norm, s, e, analyzedFlag, anomalyFlag, smin, smax, trainFilter, hide);
        if (ids != 0) {
            List<List<Object>> idRows = new ArrayList<>();
            for (Map<String, Object> r : modelMapper.selectUltraPacketIds(
                    norm, s, e, analyzedFlag, anomalyFlag, smin, smax, trainFilter, hide, IDS_LIMIT)) {
                idRows.add(List.of(
                    ((Number) r.get("id")).longValue(),
                    Values.fmt(Values.toLdt(r.get("receivedAt")))
                ));
            }
            return Map.of("total", totalVal, "limit", IDS_LIMIT, "ids", idRows);
        }

        int safeSize = Math.max(1, Math.min(100, size));
        long pages = Math.max(1, (totalVal + safeSize - 1) / safeSize);
        long safePage = Math.max(1, Math.min(page, pages));
        List<Map<String, Object>> rows = modelMapper.selectUltraPackets(
            norm, s, e, analyzedFlag, anomalyFlag, smin, smax, trainFilter, hide, manualModel, safeSize, (safePage - 1) * safeSize);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("total", totalVal);
        out.put("page", safePage);
        out.put("pages", pages);
        out.put("size", safeSize);
        out.put("rows", rows);
        return out;
    }

    /** 단일 초음파 패킷의 스펙트럼/dB 분석 결과({@link DspService})와 모델별 추론 이력을 함께 조회한다. */
    @GetMapping("/packets/{packetId}")
    public Map<String, Object> packetDetail(
            @AuthenticationPrincipal AppUserPrincipal user,
            @PathVariable long packetId) {
        PacketAccessService.PacketRef ref = packets.requirePacket(user, packetId, ULTRASONIC);
        Map<String, Object> computed = dsp.ultrasonic(List.of(packetId));
        Map<String, Object> out = new LinkedHashMap<>();
        Object items = computed.get("items");
        if (items instanceof List<?> list && !list.isEmpty() && list.get(0) instanceof Map<?, ?> first) {
            first.forEach((k, v) -> out.put(String.valueOf(k), v));
        }
        out.put("id", ref.id());
        out.put("mac", ref.mac());
        out.put("dbFormula", computed.get("dbFormula"));
        out.put("history", modelMapper.selectPacketInferHistory(packetId));
        return out;
    }

    // ---------------- 모델 목록 · 상세 ----------------
    /** 사용자 권한 스코프 내 진단모델 목록을 조회한다({@code mac} 지정 시 해당 장치 활성 모델 표시 포함). */
    @GetMapping
    public Map<String, Object> listModels(
            @AuthenticationPrincipal AppUserPrincipal user,
            @RequestParam(defaultValue = "") String mac,
            @RequestParam(defaultValue = "ultrasonic") String domain) {
        // 기본은 초음파만(기존 화면 호환). domain=vibration 진동만, domain=all 전체.
        String domainFilter = "all".equals(domain) ? null : ("vibration".equals(domain) ? "vibration" : "ultrasonic");
        Map<String, Long> vibActive = new LinkedHashMap<>();
        Long activeId = null;
        String norm = Values.normalizeMac(mac);
        Set<String> allowed = Set.of();
        if (!norm.isEmpty()) {
            access.requireMacAccess(user, norm);
            activeId = deviceMapper.findActiveModelIdByMac(norm);
            for (Map<String, Object> a : deviceMapper.selectVibActiveModels(norm)) {
                vibActive.put(Values.str(a.get("sensorType")), Values.toLongOr(a.get("modelId"), 0));
            }
        } else if (!user.isAdmin()) {
            allowed = access.allowedMacs(user);
        }
        List<Map<String, Object>> rows = modelMapper.selectModels(domainFilter, norm, user.isAdmin(), allowed);
        for (Map<String, Object> r : rows) {
            models.normalizeRow(r);
            r.put("preprocess", preprocessSummary(r, Values.asMap(r.remove("preprocessConfig"))));
            if (!norm.isEmpty()) {
                long id = ((Number) r.get("id")).longValue();
                if (ModelService.isVibration(r)) {
                    Long a = vibActive.get(Values.str(r.get("sensorType")));
                    r.put("isActive", a != null && a == id);
                } else {
                    r.put("isActive", activeId == null ? ModelService.isDefault(r) : activeId == id);
                }
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", rows);
        if (!norm.isEmpty()) {
            out.put("activeModelId", activeId);
            out.put("vibActive", vibActive);
        }
        return out;
    }

    /** 화면용 전처리 요약: 진동은 스냅샷 요약, 초음파 HOKO는 스냅샷 그대로(요약 문구 포함), 초음파 ProtoNet은 없음. */
    private static Map<String, Object> preprocessSummary(Map<String, Object> model, Map<String, Object> cfg) {
        if (cfg == null) return null;
        return ModelService.isVibration(model) ? VibModelService.configSummary(cfg) : cfg;
    }

    /** 단일 진단모델의 상세 정보(정상 점수 분포·학습 패킷 수·적용 장치 목록·추론 통계)를 조회한다. */
    @GetMapping("/{id}")
    public Map<String, Object> modelDetail(
            @AuthenticationPrincipal AppUserPrincipal user,
            @PathVariable long id) {
        Map<String, Object> m = models.requireModel(user, id);
        m.put("trainScores", settings.parseJson(modelMapper.findModelTrainScores(id)));
        m.put("packetCount", modelMapper.countModelPackets(id));

        Set<String> allowed = user.isAdmin() ? Set.of() : access.allowedMacs(user);
        m.put("appliedDevices", modelMapper.selectAppliedDevices(id, ModelService.isVibration(m), ModelService.isDefault(m),
            user.isAdmin(), allowed));
        m.put("preprocess", preprocessSummary(m, Values.asMap(m.get("preprocessConfig"))));
        m.put("inferStats", modelMapper.selectModelInferStats(id, user.isAdmin(), allowed));
        return m;
    }

    /** 특정 진단모델 학습에 투입된 초음파 패킷 목록을 조회한다. */
    @GetMapping("/{id}/packets")
    public Map<String, Object> modelPackets(
            @AuthenticationPrincipal AppUserPrincipal user,
            @PathVariable long id) {
        models.requireModel(user, id);
        return Map.of("items", modelMapper.selectModelPackets(id));
    }

    // ---------------- 학습 ----------------
    /**
     * 선택된 초음파 패킷(5~500건, 단일 MAC)으로 새 CNN 진단모델 비동기 학습을 시작한다(운영자 이상).
     * <p>
     * 패킷 존재·초음파 종류·MAC 권한·하이퍼파라미터 범위를 검증한 뒤 {@link ModelService#startTraining}으로 직렬화 시작한다.
     */
    @PostMapping("/train")
    public ResponseEntity<Map<String, Object>> train(
            @AuthenticationPrincipal AppUserPrincipal user,
            @RequestBody Map<String, Object> body,
            HttpServletRequest req) {
        access.requireOperatorOrAdmin(user);
        String name = Values.str(body.get("name"));
        if (name.isEmpty() || name.length() > 60) throw ApiException.badRequest("모델명은 1~60자로 입력하세요.");
        String mac = Values.requireMac(body.get("mac"));
        access.requireMacAccess(user, mac);
        String sensorType = Values.str(body.get("sensorType")).toUpperCase(java.util.Locale.ROOT);
        if (sensorType.equals("PIEZO") || sensorType.equals("ADXL")) {
            return trainVibration(user, body, name, mac, sensorType, req);
        }
        List<Long> ids = Values.longList(body.get("packetIds"), "packetIds");
        if (ids.size() < ModelService.MIN_TRAIN_PACKETS || ids.size() > ModelService.MAX_TRAIN_PACKETS) {
            throw ApiException.badRequest("학습 데이터는 " + ModelService.MIN_TRAIN_PACKETS + "~" + ModelService.MAX_TRAIN_PACKETS
                + "건이어야 합니다(현재 " + ids.size() + "건).");
        }
        List<PacketAccessService.PacketRef> refs = packets.requirePackets(user, ids, ULTRASONIC, ModelService.MAX_TRAIN_PACKETS);
        List<Long> other = refs.stream().filter(r -> !r.mac().equals(mac)).map(PacketAccessService.PacketRef::id).limit(5).toList();
        if (!other.isEmpty()) throw ApiException.badRequest("다른 센서의 데이터가 섞여 있습니다(패킷 " + other + ").");

        boolean hoko = isHoko(body);
        Map<String, Object> params = trainParams(body, hoko);

        Map<String, Object> res = models.startTraining(user, new ModelService.TrainRequest(mac, name, ids, params,
            hoko ? ModelService.ARCH_ULTRA_HOKO : ModelService.ARCH_ULTRA));
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("modelId", res.get("modelId"));
        detail.put("name", name);
        detail.put("packetCount", ids.size());
        detail.put("arch", res.get("arch"));
        detail.put("params", params);
        audit.record(user, "MODEL_TRAIN", mac, detail, req);
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(res);
    }

    /** 학습 하이퍼파라미터 검증(초음파·진동 공통). */
    /**
     * 학습 알고리즘 선택: {@code algorithm}이 {@code hoko}면 HOKO, 없거나 {@code protonet}이면 기존 ProtoNet.
     */
    static boolean isHoko(Map<String, Object> body) {
        String a = Values.str(body.get("algorithm")).toLowerCase(java.util.Locale.ROOT);
        if (a.isEmpty() || a.equals("protonet")) return false;
        if (a.equals("hoko")) return true;
        throw ApiException.badRequest("algorithm은 protonet 또는 hoko입니다.");
    }

    /** HOKO 기본 학습률(ai_server diag_train과 같음). */
    static final double HOKO_DEFAULT_LR = 1e-4;

    private static Map<String, Object> trainParams(Map<String, Object> body, boolean hoko) {
        Map<String, Object> p = Values.asMap(body.get("params"));
        Map<String, Object> src = p != null ? p : body;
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
    private ResponseEntity<Map<String, Object>> trainVibration(AppUserPrincipal user, Map<String, Object> body, String name,
                                                               String mac, String sensorType, HttpServletRequest req) {
        List<Long> ids = List.of();
        List<String> setKeys = List.of();
        int count;
        if (sensorType.equals("ADXL")) {
            setKeys = stringList(body.get("setKeys"), "setKeys");
            count = setKeys.size();
        } else {
            ids = Values.longList(body.get("packetIds"), "packetIds");
            count = ids.size();
        }
        if (count < ModelService.MIN_TRAIN_PACKETS || count > ModelService.MAX_TRAIN_PACKETS) {
            throw ApiException.badRequest("학습 데이터는 " + ModelService.MIN_TRAIN_PACKETS + "~" + ModelService.MAX_TRAIN_PACKETS
                + (sensorType.equals("ADXL") ? "세트" : "건") + "이어야 합니다(현재 " + count + ").");
        }
        if (!ids.isEmpty()) {
            List<PacketAccessService.PacketRef> refs = packets.requirePackets(user, ids, Set.of("PIEZO"), ModelService.MAX_TRAIN_PACKETS);
            List<Long> other = refs.stream().filter(r -> !r.mac().equals(mac)).map(PacketAccessService.PacketRef::id).limit(5).toList();
            if (!other.isEmpty()) throw ApiException.badRequest("다른 센서의 데이터가 섞여 있습니다(패킷 " + other + ").");
        }
        boolean hoko = isHoko(body);
        Map<String, Object> params = trainParams(body, hoko);
        Map<String, Object> res = vib.startTraining(user, new VibModelService.TrainRequest(mac, name, sensorType, ids, setKeys, params,
            hoko ? VibFeatures.ARCH_HOKO : VibFeatures.ARCH));
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("modelId", res.get("modelId"));
        detail.put("name", name);
        detail.put("sensorType", sensorType);
        detail.put("arch", res.get("arch"));
        detail.put("sampleCount", res.get("packetCount"));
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
    public Map<String, Object> trainStatus(
            @AuthenticationPrincipal AppUserPrincipal user,
            @PathVariable long id) {
        access.requireOperatorOrAdmin(user);
        Map<String, Object> m = models.requireModel(user, id);
        if ("training".equals(m.get("status"))) {
            models.syncTrainingStatus(id);
            m = models.requireModel(user, id);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        for (String k : List.of("id", "name", "mac", "status", "error", "sampleCount", "threshold", "scoreMin",
                "scoreMax", "scoreMean", "trainSeconds", "trainEstimate", "createdAt", "trainedAt")) {
            out.put(k, m.get(k));
        }
        if ("training".equals(m.get("status"))) {
            Map<String, Object> ready = internal.probeReady(true, Duration.ofSeconds(4));
            Map<String, Object> active = Values.asMap(ready.get("active_train"));
            boolean running = active != null && Values.toLongOr(active.get("modelId"), -1) == id;
            out.put("running", running);
            out.put("elapsedSeconds", running ? active.get("elapsedSeconds") : null);
            out.put("aiServerReachable", Boolean.TRUE.equals(ready.get("reachable")));
        }
        return out;
    }

    /** 진행 중인({@code training}) 진단모델 학습을 취소하고 감사 로그를 남긴다(운영자 이상). */
    @PostMapping("/train/{id}/cancel")
    public Map<String, Object> cancelTrain(
            @AuthenticationPrincipal AppUserPrincipal user,
            @PathVariable long id,
            HttpServletRequest req) {
        access.requireOperatorOrAdmin(user);
        Map<String, Object> m = models.requireModel(user, id);
        if (!"training".equals(m.get("status"))) {
            throw ApiException.conflict("NOT_TRAINING", "학습 중인 모델이 아닙니다(현재 상태: " + m.get("status") + ").");
        }
        Map<String, Object> res = models.cancelTraining(id);
        audit.record(user, "MODEL_TRAIN_CANCEL", macOf(m), Map.of("modelId", id), req);
        return res;
    }

    // ---------------- 이름 · 임계치 · 삭제 ----------------
    /** 사용자 학습 모델의 이름을 변경한다(기본 모델 불가, 운영자 이상). */
    @PatchMapping("/{id}/name")
    public Map<String, Object> rename(
            @AuthenticationPrincipal AppUserPrincipal user,
            @PathVariable long id,
            @RequestBody Map<String, Object> body,
            HttpServletRequest req) {
        access.requireOperatorOrAdmin(user);
        Map<String, Object> m = models.requireModel(user, id);
        if (ModelService.isDefault(m)) throw ApiException.badRequest("기본 모델의 이름은 바꿀 수 없습니다.");
        String name = Values.str(body.get("name"));
        if (name.isEmpty() || name.length() > 60) throw ApiException.badRequest("모델명은 1~60자로 입력하세요.");
        modelMapper.updateModelName(id, name);
        audit.record(user, "MODEL_RENAME", macOf(m), Map.of("modelId", id, "from", String.valueOf(m.get("name")), "to", name), req);
        return Map.of("ok", true, "id", id, "name", name);
    }

    /** 진단모델의 이상 판정 임계값({@code threshold})을 조정한다(기본 모델은 ADMIN 전용, 학습 중 불가). */
    @PatchMapping("/{id}/threshold")
    public Map<String, Object> threshold(
            @AuthenticationPrincipal AppUserPrincipal user,
            @PathVariable long id,
            @RequestBody Map<String, Object> body,
            HttpServletRequest req) {
        access.requireOperatorOrAdmin(user);
        Map<String, Object> m = models.requireModel(user, id);
        if (ModelService.isDefault(m)) access.requireAdmin(user);
        Double th = Values.optDouble(body.get("threshold"), "threshold");
        if (th == null || th <= 0) throw ApiException.badRequest("임계치는 0보다 커야 합니다.");
        if ("training".equals(m.get("status"))) {
            throw ApiException.conflict("MODEL_TRAINING", "학습 중인 모델의 임계치는 바꿀 수 없습니다(학습 완료 시 덮어씀).");
        }
        modelMapper.updateModelThreshold(id, th);
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("modelId", id);
        detail.put("from", m.get("threshold"));
        detail.put("to", th);
        audit.record(user, "MODEL_THRESHOLD", macOf(m), detail, req);
        return Map.of("ok", true, "id", id, "threshold", th);
    }

    /** 학습 중이 아닌 사용자 정의 진단모델을 DB와 {@code sensor-ai} 모델 저장소에서 삭제한다(운영자 이상). */
    @DeleteMapping("/{id}")
    public Map<String, Object> delete(
            @AuthenticationPrincipal AppUserPrincipal user,
            @PathVariable long id,
            HttpServletRequest req) {
        access.requireOperatorOrAdmin(user);
        Map<String, Object> m = models.requireModel(user, id);
        if (ModelService.isDefault(m)) throw ApiException.badRequest("기본 모델은 삭제할 수 없습니다.");
        if ("training".equals(m.get("status"))) {
            throw ApiException.conflict("MODEL_TRAINING", "학습 중인 모델은 삭제할 수 없습니다. 먼저 학습을 중지하세요.");
        }
        Map<String, Object> res = models.deleteModel(m);
        audit.record(user, "MODEL_DELETE", macOf(m),
            Map.of("modelId", id, "name", String.valueOf(m.get("name")), "fileDeleted", res.get("fileDeleted")), req);
        return res;
    }

    // ---------------- 수동 추론 · 이력 ----------------
    /** 지정된 {@code ready} 모델로 단일 초음파 패킷을 {@code sensor-ai}에 수동 추론 요청한다(운영자 이상). */
    @PostMapping("/infer")
    public Map<String, Object> infer(
            @AuthenticationPrincipal AppUserPrincipal user,
            @RequestBody Map<String, Object> body) {
        access.requireOperatorOrAdmin(user);
        long modelId = Values.reqLong(body.get("modelId"), "modelId");
        Map<String, Object> m = models.requireModel(user, modelId);
        if (!"ready".equals(m.get("status"))) {
            throw ApiException.badRequest("학습이 완료(ready)된 모델만 추론할 수 있습니다(현재: " + m.get("status") + ").");
        }
        if (ModelService.isVibration(m)) {
            String sensorType = VibModelService.normType(m.get("sensorType"));
            if (sensorType.equals("ADXL")) {
                String mac = Values.requireMac(body.get("mac"));
                access.requireMacAccess(user, mac);
                String setKey = Values.str(body.get("setKey"));
                if (setKey.isEmpty()) throw ApiException.badRequest("ADXL 모델은 setKey가 필요합니다.");
                return vib.inferManual(user, m, mac, null, setKey);
            }
            long pid = Values.reqLong(body.get("packetId"), "packetId");
            PacketAccessService.PacketRef ref = packets.requirePacket(user, pid, Set.of("PIEZO"));
            return vib.inferManual(user, m, ref.mac(), pid, null);
        }
        long packetId = Values.reqLong(body.get("packetId"), "packetId");
        packets.requirePacket(user, packetId, ULTRASONIC);
        return models.inferManual(user, m, packetId);
    }

    /** 자동/수동 추론 이력({@code ai_infer})을 모델·MAC·소스·기간·이상 여부 필터로 페이징 조회한다. */
    @GetMapping("/history")
    public Map<String, Object> history(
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
            if (allowed.isEmpty()) return Map.of("total", 0, "page", 1, "pages", 1, "size", size, "rows", List.of());
        }
        String srcFilter = ("auto".equals(source) || "manual".equals(source)) ? source : null;
        String s = Values.dateParam(start, false, "start");
        String e = Values.dateParam(end, true, "end");
        Boolean anomalyFlag = "Y".equalsIgnoreCase(anomaly) ? Boolean.TRUE
            : ("N".equalsIgnoreCase(anomaly) ? Boolean.FALSE : null);

        long totalVal = modelMapper.countInferHistory(norm, user.isAdmin(), allowed, modelId, domainFilter, srcFilter, s, e, anomalyFlag);
        int safeSize = Math.max(1, Math.min(200, size));
        long pages = Math.max(1, (totalVal + safeSize - 1) / safeSize);
        long safePage = Math.max(1, Math.min(page, pages));
        List<Map<String, Object>> rows = modelMapper.selectInferHistory(
            norm, user.isAdmin(), allowed, modelId, domainFilter, srcFilter, s, e, anomalyFlag, safeSize, (safePage - 1) * safeSize);
        for (Map<String, Object> r : rows) settings.parseJsonFields(r, "detailJson");

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("total", totalVal);
        out.put("page", safePage);
        out.put("pages", pages);
        out.put("size", safeSize);
        out.put("rows", rows);
        return out;
    }

    /** 수동(source='manual') 테스트 이력만 삭제. {ids[]} 또는 {mac, modelId?, all:true}. 비관리자는 할당 MAC 이력만. */
    @PostMapping("/history/delete")
    public Map<String, Object> deleteHistory(
            @AuthenticationPrincipal AppUserPrincipal user,
            @RequestBody Map<String, Object> body,
            HttpServletRequest req) {
        access.requireOperatorOrAdmin(user);
        List<Long> ids = Values.longList(body.get("ids"), "ids");
        boolean all = Values.bool(body.get("all"), false);
        String mac = Values.normalizeMac(Values.str(body.get("mac")));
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
        Long modelId = Values.optLong(body.get("modelId"), "modelId");
        Set<String> allowed = Set.of();
        if (!user.isAdmin()) {
            allowed = access.allowedMacs(user);
            if (allowed.isEmpty()) return Map.of("ok", true, "deleted", 0);
        }
        int deleted = modelMapper.deleteManualInferHistory(ids, mac, modelId, user.isAdmin(), allowed);
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("deleted", deleted);
        detail.put("ids", ids.size() > 50 ? ids.subList(0, 50) : ids);
        detail.put("all", all);
        detail.put("modelId", modelId);
        audit.record(user, "INFER_HISTORY_DELETE", mac, detail, req);
        return Map.of("ok", true, "deleted", deleted);
    }

    // ---------------- Phase E 진동 AI ----------------
    /**
     * 진동 학습·추론 대상 표본 목록. PIEZO는 패킷 1건, ADXL은 X·Y·Z가 모두 모인 세트 1개가 1행이다.
     * {@code ids != 0}이면 일괄 선택용 {@code [key, receivedAt]} 목록(최대 5,000건)을 돌려준다.
     */
    @GetMapping("/vib-samples")
    public Map<String, Object> listVibSamples(
            @AuthenticationPrincipal AppUserPrincipal user,
            @RequestParam(defaultValue = "") String mac,
            @RequestParam(defaultValue = "ADXL") String sensorType,
            @RequestParam(defaultValue = "") String start,
            @RequestParam(defaultValue = "") String end,
            @RequestParam(defaultValue = "") String analyzed,
            @RequestParam(defaultValue = "") String anomaly,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "10") int size,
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
        String s = Values.dateParam(start, false, "start");
        String e = Values.dateParam(end, true, "end");
        String analyzedFlag = "Y".equalsIgnoreCase(analyzed) ? "Y" : ("N".equalsIgnoreCase(analyzed) ? "N" : null);
        Boolean anomalyFlag = "Y".equalsIgnoreCase(anomaly) ? Boolean.TRUE : ("N".equalsIgnoreCase(anomaly) ? Boolean.FALSE : null);
        long total = modelMapper.countVibSamples(norm, type, s, e, analyzedFlag, anomalyFlag, trainFilter, hide);
        if (ids != 0) {
            List<List<Object>> keys = new ArrayList<>();
            for (Map<String, Object> r : modelMapper.selectVibSamples(norm, type, s, e, analyzedFlag, anomalyFlag, trainFilter, hide, IDS_LIMIT, 0)) {
                keys.add(List.of(Values.str(r.get("sampleKey")), Values.fmt(Values.toLdt(r.get("receivedAt")))));
            }
            return Map.of("total", total, "limit", IDS_LIMIT, "ids", keys);
        }
        int safeSize = Math.max(1, Math.min(100, size));
        long pages = Math.max(1, (total + safeSize - 1) / safeSize);
        long safePage = Math.max(1, Math.min(page, pages));
        List<Map<String, Object>> rows = modelMapper.selectVibSamples(norm, type, s, e, analyzedFlag, anomalyFlag, trainFilter, hide,
            safeSize, (safePage - 1) * safeSize);
        for (Map<String, Object> r : rows) settings.parseJsonFields(r, "detailJson");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("sensorType", type);
        out.put("total", total);
        out.put("page", safePage);
        out.put("pages", pages);
        out.put("size", safeSize);
        out.put("rows", rows);
        return out;
    }

    /** 진동 표본 1건의 추론 이력(PIEZO packetId / ADXL setKey). */
    @GetMapping("/vib-samples/history")
    public Map<String, Object> vibSampleHistory(
            @AuthenticationPrincipal AppUserPrincipal user,
            @RequestParam(defaultValue = "") String mac,
            @RequestParam(defaultValue = "0") long packetId,
            @RequestParam(defaultValue = "") String setKey) {
        String norm;
        if (!setKey.isEmpty()) {
            norm = Values.requireMac(mac);
            access.requireMacAccess(user, norm);
        } else {
            norm = packets.requirePacket(user, packetId, Set.of("PIEZO")).mac();
        }
        List<Map<String, Object>> rows = modelMapper.selectVibSampleInferHistory(norm, setKey.isEmpty() ? packetId : null,
            setKey.isEmpty() ? null : setKey);
        for (Map<String, Object> r : rows) settings.parseJsonFields(r, "detailJson");
        return Map.of("mac", norm, "rows", rows);
    }

    /** 진동 자동 추론·이중 알람 설정 조회. */
    @GetMapping("/vib-settings")
    public Map<String, Object> vibSettings() {
        return vib.vibSettings().toMap();
    }

    /** 진동 자동 추론·이중 알람 설정 변경(ADMIN). minSrssMmS=0이면 유휴 판정을 끈다. */
    @PutMapping("/vib-settings")
    public Map<String, Object> putVibSettings(
            @AuthenticationPrincipal AppUserPrincipal user,
            @RequestBody Map<String, Object> body,
            HttpServletRequest req) {
        access.requireAdmin(user);
        VibModelService.VibSettings cur = vib.vibSettings();
        Map<String, Object> merged = new LinkedHashMap<>(cur.toMap());
        for (String k : List.of("enabled", "minSrssMmS", "incompleteGraceS", "alarmStreak")) {
            if (body.containsKey(k)) merged.put(k, body.get(k));
        }
        Double min = Values.optDouble(merged.get("minSrssMmS"), "minSrssMmS");
        if (min == null || min < 0 || min > 100) throw ApiException.badRequest("minSrssMmS는 0~100 mm/s 입니다.");
        Double grace = Values.optDouble(merged.get("incompleteGraceS"), "incompleteGraceS");
        if (grace == null || grace < 0 || grace > 3600) throw ApiException.badRequest("incompleteGraceS는 0~3600초 입니다.");
        Values.intInRange(merged.get("alarmStreak"), "alarmStreak", VibModelService.DEFAULT_ALARM_STREAK, 1, 20);
        VibModelService.VibSettings next = VibModelService.VibSettings.of(merged);
        vib.saveVibSettings(next);
        audit.record(user, "VIB_AUTO_INFER_SETTINGS", "", next.toMap(), req);
        return next.toMap();
    }

    /** 감사 로그의 {@code target_mac} 기록용: 공용 모델({@code *})은 빈 문자열로 정규화한다. */
    private static String macOf(Map<String, Object> m) {
        String mac = String.valueOf(m.get("mac"));
        return "*".equals(mac) ? "" : mac;
    }
}
