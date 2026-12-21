package com.sensorplatform.model.service;

import com.sensorplatform.common.client.InternalApiClient;
import com.sensorplatform.common.error.ApiException;
import com.sensorplatform.common.security.AppUserPrincipal;
import com.sensorplatform.common.support.Values;
import com.sensorplatform.dsp.Py;
import com.sensorplatform.dsp.VibFeatures;
import com.sensorplatform.model.dto.InferResponse;
import com.sensorplatform.model.dto.TrainStartResponse;
import com.sensorplatform.model.vo.AiModelVO;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;

/**
 * 진동 AI(Phase E, PIEZO 1축 · ADXL 3축 One-Class ProtoNet) 학습·수동 추론 서비스.
 * <p>
 * - 표본 단위: PIEZO는 패킷 1건, ADXL은 X·Y·Z가 모두 모인 {@code set_key} 1개.
 * - 특징은 Spring이 {@link VibFeatures}로 만든다(g 환산 Welch PSD log10, 학습 시점 설정을 {@code preprocess_config}에 고정).
 * - 설비 정지(유휴) 표본은 3축 합성 속도 SRSS가 {@code auto_infer_vib.minSrssMmS} 미만이면 학습·자동 추론에서 뺀다.
 * - {@code sensor-ai}는 DB에 접근하지 않으므로 모델 행·학습 패킷·추론 기록은 모두 여기서 쓴다.
 * 학습 상태 동기화·취소·삭제는 초음파와 같은 {@link ModelService} 경로를 그대로 쓴다.
 */
public interface VibModelService {


    /** 진동 자동 추론 설정 키({@code app_setting}). */
    public static final String SETTING_KEY = "auto_infer_vib";

    public static final double DEFAULT_MIN_SRSS_MMS = 0.3;

    public static final double DEFAULT_INCOMPLETE_GRACE_S = 120.0;

    public static final int DEFAULT_ALARM_STREAK = 2;


    // ---------------- 설정 ----------------

    /** 진동 자동 추론·이중 알람 설정. */
    public record VibSettings(boolean enabled, double minSrssMmS, double incompleteGraceS, int alarmStreak) {
        public static VibSettings of(Map<String, Object> m) {
            Map<String, Object> v = m == null ? Map.of() : m;
            Double min = Values.toDouble(v.get("minSrssMmS"));
            Double grace = Values.toDouble(v.get("incompleteGraceS"));
            long streak = Values.toLongOr(v.get("alarmStreak"), DEFAULT_ALARM_STREAK);
            return new VibSettings(
                Values.bool(v.get("enabled"), true),
                min == null || min.isNaN() || min < 0 ? DEFAULT_MIN_SRSS_MMS : min,
                grace == null || grace.isNaN() || grace < 0 ? DEFAULT_INCOMPLETE_GRACE_S : grace,
                (int) Math.max(1, Math.min(20, streak)));
        }

        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("enabled", enabled);
            m.put("minSrssMmS", minSrssMmS);
            m.put("incompleteGraceS", incompleteGraceS);
            m.put("alarmStreak", alarmStreak);
            return m;
        }
    }


    VibSettings vibSettings();


    void saveVibSettings(VibSettings s);


    /** 활성 통계 기준(id, settings). 없으면 공장 기본 통계 설정. */
    @SuppressWarnings("unchecked")
    Map<String, Object> activeStatSettings();


    // ---------------- 표본 ----------------

    /** 표본 1건: 측정 + 기록할 패킷 ID(ADXL은 X/Y/Z 3개) + 대표 패킷(마지막 축). */
    public record Sample(VibFeatures.Measurement measurement, List<Long> packetIds, String setKey, long representativeId,
                         String mac) {}


    public static String normType(Object raw) {
        String t = Values.str(raw).toUpperCase(Locale.ROOT);
        if (!t.equals("PIEZO") && !t.equals("ADXL")) throw ApiException.badRequest("sensorType은 PIEZO 또는 ADXL이어야 합니다.");
        return t;
    }


    /** PIEZO 패킷 ID 또는 ADXL 세트 키로 표본을 읽는다(다른 MAC·종류는 제외, ADXL은 3축이 다 있는 세트만). */
    List<Sample> loadSamples(String mac, String sensorType, List<Long> packetIds, List<String> setKeys);


    public static Sample piezoSample(Map<String, Object> row) {
        long id = ((Number) row.get("id")).longValue();
        Map<String, Map<String, Object>> rows = new LinkedHashMap<>();
        rows.put("PIEZO", row);
        return new Sample(new VibFeatures.Measurement("PIEZO", rows), List.of(id), null, id, Values.str(row.get("mac")));
    }


    /** ADXL 행(id 오름차순)을 set_key별로 묶어 X·Y·Z가 다 있는 세트만 표본으로. 같은 축이 여럿이면 마지막(id 최대). */
    public static List<Sample> groupAdxl(List<Map<String, Object>> rows) {
        Map<String, Map<String, Map<String, Object>>> bySet = new LinkedHashMap<>();
        for (Map<String, Object> row : rows) {
            String key = Values.str(row.get("set_key"));
            String axis = Values.str(row.get("axis")).toUpperCase(Locale.ROOT);
            if (key.isEmpty() || !VibFeatures.ADXL_CHANNELS.contains(axis)) continue;
            bySet.computeIfAbsent(key, k -> new LinkedHashMap<>()).put(axis, row);
        }
        List<Sample> out = new ArrayList<>();
        for (Map.Entry<String, Map<String, Map<String, Object>>> e : bySet.entrySet()) {
            Map<String, Map<String, Object>> axes = e.getValue();
            if (!axes.keySet().containsAll(VibFeatures.ADXL_CHANNELS)) continue;
            Map<String, Map<String, Object>> ordered = new LinkedHashMap<>();
            List<Long> ids = new ArrayList<>();
            long last = 0;
            for (String ax : VibFeatures.ADXL_CHANNELS) {
                Map<String, Object> r = axes.get(ax);
                ordered.put(ax, r);
                long id = ((Number) r.get("id")).longValue();
                ids.add(id);
                last = Math.max(last, id);
            }
            out.add(new Sample(new VibFeatures.Measurement("ADXL", ordered), ids, e.getKey(), last,
                Values.str(axes.get("X").get("mac"))));
        }
        return out;
    }


    // ---------------- 학습 ----------------

    /** {@code arch}: {@code vib_protonet}(기본) 또는 {@code vib_hoko}. */
    public record TrainRequest(String mac, String name, String sensorType, List<Long> packetIds, List<String> setKeys,
                               Map<String, Object> params, String arch) {
        public TrainRequest(String mac, String name, String sensorType, List<Long> packetIds, List<String> setKeys,
                            Map<String, Object> params) {
            this(mac, name, sensorType, packetIds, setKeys, params, VibFeatures.ARCH);
        }
    }


    /**
     * 진동 표본을 특징으로 바꿔 {@code ai_model}(training)을 기록하고 sensor-ai에 비동기 학습을 요청한다.
     * 손상 표본·유휴(설비 정지) 표본은 빼고, 남은 건수가 최소 건수에 못 미치면 400.
     */
    @SuppressWarnings("unchecked")
    TrainStartResponse startTraining(AppUserPrincipal user, TrainRequest r);


    // ---------------- 추론 ----------------

    /** sensor-ai 진동 추론 결과. */
    public record InferResult(double score, Map<String, Object> detail) {}


    /** 특징 1건을 sensor-ai로 추론한다(자동 추론 잡과 같은 호출). */
    @SuppressWarnings("unchecked")
    public static InferResult callInfer(InternalApiClient internal, String fileKey, List<List<Double>> features) {
        Map<String, Object> res = internal.callCompute(HttpMethod.POST, "/internal/ai/infer",
            Map.of("fileKey", fileKey, "features", features), Duration.ofSeconds(60));
        Double score = Values.toDouble(res.get("score"));
        if (score == null || score.isNaN()) throw ApiException.upstream(HttpStatus.BAD_GATEWAY, "AI 추론 응답에 점수가 없습니다.");
        Map<String, Object> detail = null;
        if (res.get("results") instanceof List<?> list && !list.isEmpty() && list.get(0) instanceof Map<?, ?> first) {
            detail = Values.asMap(first.get("detail"));
        }
        return new InferResult(score, detail);
    }


    /** {@code ai_model.preprocess_config}(파싱 전 문자열 또는 맵). */
    Map<String, Object> configOf(AiModelVO model);


    /** 진동 모델로 표본 1건(PIEZO packetId 또는 ADXL setKey)을 수동 추론해 {@code ai_infer}에 기록한다. */
    InferResponse inferManual(AppUserPrincipal user, AiModelVO model, String mac, Long packetId, String setKey);


    /** 표시용: 전처리 스냅샷 요약(필터·창·주파수 격자). */
    public static Map<String, Object> configSummary(Map<String, Object> cfg) {
        if (cfg == null) return null;
        Map<String, Object> s = Values.asMap(cfg.get("settings"));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("sensorType", cfg.get("sensorType"));
        out.put("channels", cfg.get("channels"));
        out.put("arch", cfg.get("arch"));
        if (VibFeatures.ARCH_HOKO.equals(cfg.get("arch"))) {
            out.put("fsHz", cfg.get("fsHz"));
            out.put("samples", cfg.get("samples"));
            out.put("gPerCount", cfg.get("gPerCount"));
            out.put("statProfileId", cfg.get("statProfileId"));
            out.put("summary", Py.str(cfg.get("sensorType")) + " · g 파형 " + cfg.get("samples") + "샘플 @ "
                + Math.round(Py.toFloat(cfg.get("fsHz"))) + "Hz (DC 제거) · HOKO");
            return out;
        }
        out.put("bins", cfg.get("bins"));
        out.put("fMaxHz", cfg.get("fMaxHz"));
        out.put("psd", cfg.get("psd"));
        out.put("statProfileId", cfg.get("statProfileId"));
        if (s != null) {
            out.put("filters", s.get("filters"));
            out.put("window", s.get("window"));
            out.put("gPerLsb", s.get("g_per_lsb"));
        }
        out.put("summary", Py.str(cfg.get("sensorType")) + " · 0~" + Math.round(Py.toFloat(cfg.get("fMaxHz"))) + "Hz · "
            + cfg.get("bins") + "칸 log10 PSD(g²/Hz)");
        return out;
    }
}
