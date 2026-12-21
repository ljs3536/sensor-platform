package com.sensorplatform.model.service;

import com.sensorplatform.common.dto.OkResponse;
import com.sensorplatform.common.security.AppUserPrincipal;
import com.sensorplatform.dsp.Decode;
import com.sensorplatform.model.dto.InferResponse;
import com.sensorplatform.model.dto.TrainStartResponse;
import com.sensorplatform.model.vo.AiModelVO;
import com.sensorplatform.model.vo.ModelDetailVO;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 진단모델 학습·추론·삭제·상태 동기화 서비스 (Phase D3/D4: DB 미접근 순수 {@code sensor-ai} 연동).
 * <p>
 * - Spring이 패킷을 DB에서 읽어 Java {@link Decode#decodeUltrasonicHex}로 320빈 특징 배열을 추출해 {@code sensor-ai}에 전달한다.
 * - {@code sensor-ai}는 DB에 접근하지 않고 모델 파일·추론 점수만 반환하며, 모든 DB 기록({@code ai_model}, {@code ai_infer})은 Spring이 담당한다.
 */
public interface ModelService {


    public static final String DEFAULT_FILE_KEY = "default";

    public static final int MIN_TRAIN_PACKETS = 5;

    public static final int MAX_TRAIN_PACKETS = 500;


    /** 모델 행 조회 + 접근 권한 검증. 공용 기본 모델(mac='*')은 모두 조회 가능, 전용 모델은 해당 MAC 권한 필요. */
    ModelDetailVO requireModel(AppUserPrincipal user, long id);


    /** {@code ai_model} 조회 행의 JSON 원문({@code *Json})을 객체로 풀어 채운다. */
    void normalizeRow(AiModelVO m);


    /** 모델이 삭제·수정 불가한 시스템 기본 공용 모델인지 판별한다. */
    public static boolean isDefault(AiModelVO model) {
        return Boolean.TRUE.equals(model.getIsDefault()) || DEFAULT_FILE_KEY.equals(model.getFileKey());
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
    TrainStartResponse startTraining(AppUserPrincipal user, TrainRequest r);


    // ---------------- 학습 완료/실패 동기화 ----------------
    /** {@code sensor-ai}의 학습 진행/완료 결과를 조회해 DB {@code ai_model}에 반영한다. */
    Map<String, Object> syncTrainingStatus(long modelId);


    /** DB에 {@code training} 상태로 남아 있는 모델들을 {@code sensor-ai}와 동기화한다. */
    void syncAllTrainingModels();


    /**
     * Spring 기동 시 고아 {@code training} 행 정리 및 {@code sensor-ai} 고아 모델 파일 정리를 수행한다.
     * ({@code sensor-ai}는 DB에 접근하지 않으므로 Spring이 유효 {@code fileKey} 목록을 전달한다.)
     */
    void reconcileOrphansOnStartup();


    // ---------------- 수동 추론 (Java 디코드 → sensor-ai 특징 추론 → Spring DB INSERT) ----------------
    /** 진동(PIEZO·ADXL) 모델 여부. */
    public static boolean isVibration(AiModelVO model) {
        return "vibration".equals(model.getSensorDomain());
    }


    /** 지정된 {@code ready} 모델로 단일 초음파 패킷을 수동 추론하고 {@code ai_infer}에 직접 기록한다. */
    InferResponse inferManual(AppUserPrincipal user, AiModelVO model, long packetId);


    // ---------------- 학습 취소 ----------------
    /** 진행 중 학습을 취소한다(AI 서버에 연결할 수 없으면 DB 상태만 바꾼다). */
    OkResponse cancelTraining(long modelId);


    // ---------------- 삭제 ----------------
    /** 모델 행과 AI 서버의 모델 파일을 지운다. 파일까지 지웠으면 {@code true}(실패한 파일은 AI 서버 재기동 시 정리). */
    boolean deleteModel(AiModelVO model);


    // ---------------- 이름 · 임계치 ----------------
    /** 모델 이름 변경 */
    void renameModel(long id, String name);


    /** 이상 판정 임계값 변경 */
    void changeThreshold(long id, double threshold);
}
