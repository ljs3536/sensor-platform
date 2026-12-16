package com.sensorplatform.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sensorplatform.client.InternalApiClient;
import com.sensorplatform.config.AppProperties;
import com.sensorplatform.dsp.AnalysisExport;
import com.sensorplatform.dsp.DspError;
import com.sensorplatform.dsp.DspSettings;
import com.sensorplatform.dsp.PyTime;
import com.sensorplatform.dsp.ResultDiff;
import com.sensorplatform.dsp.SettingsSchema;
import com.sensorplatform.dsp.UltrasonicDb;
import com.sensorplatform.dsp.VibrationEngine;
import com.sensorplatform.error.ApiException;
import com.sensorplatform.mapper.PacketMapper;
import com.sensorplatform.mapper.StatsMapper;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/**
 * 진동·초음파 신호 계산과 계산 설정 검증·기본값의 단일 창구 (Phase D).
 * <p>
 * 계산 엔진은 {@code DSP_ENGINE}(app.dsp-engine)으로 고른다.
 * <ul>
 *   <li>{@code java}(기본): {@code com.sensorplatform.dsp} Java 엔진만 쓴다.</li>
 *   <li>{@code shadow}: compute와 Java를 둘 다 계산해 <b>응답은 compute 값</b>, 차이는 로그·카운터로 남긴다(D2 병행 비교).</li>
 *   <li>{@code compute}: 이전처럼 sensor-compute-ai 내부 API만 호출한다(되돌림용).</li>
 * </ul>
 * 계산 오류({@link DspError}, Python ValueError 대응)는 400, 그 밖의 예외는 500으로 바꾼다.
 */
@Service
public class DspService {

    private static final Logger log = LoggerFactory.getLogger(DspService.class);
    /** 생성 시각·압축 바이트가 들어가 매번 다른 키(내보내기 파일명·ZIP 크기). */
    private static final Set<String> SHADOW_IGNORE = Set.of("filename", "size");

    public enum Engine { JAVA, SHADOW, COMPUTE }

    private final PacketMapper packetMapper;
    private final StatsMapper statsMapper;
    private final SettingStore settingStore;
    private final InternalApiClient internal;
    private final ObjectMapper mapper;
    private final Engine engine;

    private final AtomicLong shadowRuns = new AtomicLong();
    private final AtomicLong shadowMismatches = new AtomicLong();
    private final AtomicLong shadowJavaErrors = new AtomicLong();

    public DspService(PacketMapper packetMapper, StatsMapper statsMapper, SettingStore settingStore,
                      InternalApiClient internal, ObjectMapper mapper, AppProperties props) {
        this.packetMapper = packetMapper;
        this.statsMapper = statsMapper;
        this.settingStore = settingStore;
        this.internal = internal;
        this.mapper = mapper;
        this.engine = parseEngine(props.getDspEngine());
        log.info("DSP engine: {}", engine.name().toLowerCase(Locale.ROOT));
    }

    static Engine parseEngine(String raw) {
        String v = raw == null ? "" : raw.strip().toLowerCase(Locale.ROOT);
        return switch (v) {
            case "shadow" -> Engine.SHADOW;
            case "compute", "python" -> Engine.COMPUTE;
            default -> Engine.JAVA;
        };
    }

    public Engine engine() {
        return engine;
    }

    /** 병행 비교 누적 지표(비교 횟수·불일치·Java 오류). */
    public Map<String, Object> shadowStats() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("engine", engine.name().toLowerCase(Locale.ROOT));
        m.put("compared", shadowRuns.get());
        m.put("mismatches", shadowMismatches.get());
        m.put("javaErrors", shadowJavaErrors.get());
        return m;
    }

    // ---------------------------------------------------------------- 저장 설정
    /**
     * 요청 1건 동안 쓰는 저장 설정({@code app_setting}·{@code srss_limit}). DB 오류면 공장 기본값으로 계속 계산한다
     * (compute {@code load_*}와 같은 규칙).
     */
    public DspSettings settings() {
        return DspSettings.fromSaved(this::savedSetting, this::limitOf);
    }

    private Object savedSetting(String key) {
        return settingStore.getMap(key);
    }

    private Object limitOf(String mac) {
        Map<String, Object> row = statsMapper.findSrssLimitByMac(mac.replace(":", "").replace("-", ""));
        return row == null ? null : row.get("limit_mm_s");
    }

    /** 패킷 원본 행(received_at, id 순). */
    public List<Map<String, Object>> packetRows(Collection<Long> ids) {
        if (ids == null || ids.isEmpty()) return List.of();
        return packetMapper.selectPacketsForDsp(ids);
    }

    // ---------------------------------------------------------------- 공개 계산
    /** 분석·설정 화면 기본값. */
    public Map<String, Object> defaults() {
        return run("defaults", HttpMethod.GET, "/internal/compute/defaults", null, Duration.ofSeconds(5),
            () -> SettingsSchema.defaults(settings()));
    }

    /** 설정 저장 전 검증·정규화 → {@code {ok, kind, value, summary|formula}}. */
    public Map<String, Object> validate(String kind, Object value) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("kind", kind);
        body.put("value", value);
        return run("validate", HttpMethod.POST, "/internal/compute/validate", body, Duration.ofSeconds(5), () -> {
            String k = kind == null ? "" : kind.strip();
            Map<String, Object> clean = SettingsSchema.validate(k, value, settings());
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            out.put("kind", k);
            out.put("value", clean);
            if (k.equals("stat_profile")) out.put("summary", SettingsSchema.statProfileSummary(clean));
            else if (k.equals("ultrasonic_db")) out.put("formula", UltrasonicDb.describe(UltrasonicDb.clean(clean)));
            return out;
        });
    }

    /** 분석 화면 곡선·IFFT 검증. req: packetIds?, groups, options, mode, index. */
    public Map<String, Object> vibration(Map<String, Object> req) {
        return run("vibration", HttpMethod.POST, "/internal/compute/vibration", req, Duration.ofSeconds(45), () -> {
            List<List<Long>> groups = VibrationEngine.groupsOf(longs(req.get("packetIds")), groupList(req.get("groups")));
            String mode = req.get("mode") == null ? "curves" : String.valueOf(req.get("mode"));
            int index = req.get("index") instanceof Number n ? n.intValue() : 0;
            List<List<Long>> load = groups;
            if ("fft_check".equals(mode) || "ifft".equals(mode)) {
                load = List.of(groups.get(Math.max(0, Math.min(groups.size() - 1, index))));
            }
            DspSettings s = settings();
            return VibrationEngine.computeVibrationPackets(groups, index, packetRows(VibrationEngine.flatIds(load)), req.get("options"), mode, s);
        });
    }

    /** 세트/패킷별 속도 RMS 시간 이력. */
    public Map<String, Object> history(Map<String, Object> req) {
        return run("vibration-history", HttpMethod.POST, "/internal/compute/vibration-history", req, Duration.ofSeconds(90), () -> {
            List<List<Long>> groups = VibrationEngine.groupsOf(null, groupList(req.get("groups")));
            return VibrationEngine.computeVelocityHistory(groups, packetRows(VibrationEngine.flatIds(groups)), req.get("options"), settings());
        });
    }

    /** 분석 데이터 ZIP (Base64). */
    public Map<String, Object> export(Map<String, Object> req) {
        return run("vibration-export", HttpMethod.POST, "/internal/compute/vibration-export", req, Duration.ofSeconds(120), () -> {
            List<List<Long>> groups = VibrationEngine.groupsOf(null, groupList(req.get("groups")));
            return AnalysisExport.computeAnalysisExport(groups, packetRows(VibrationEngine.flatIds(groups)), req.get("options"),
                settings(), LocalDateTime.now(PyTime.KST));
        });
    }

    /** 초음파 패킷 크기(M)·추정 dB SPL. */
    public Map<String, Object> ultrasonic(List<Long> ids) {
        return run("ultrasonic", HttpMethod.POST, "/internal/compute/ultrasonic", Map.of("packetIds", ids), Duration.ofSeconds(10),
            () -> VibrationEngine.computeUltrasonicPackets(packetRows(ids), settings().ultrasonicDb()));
    }

    /** 수신 모니터 프레임 계산(curves) 또는 IFFT 검증(ifft). body: device, sensorType, frames, mode, options. */
    public Map<String, Object> frame(Map<String, Object> body) {
        return run("vibration-frame", HttpMethod.POST, "/internal/compute/vibration-frame", body, Duration.ofSeconds(10), () -> {
            List<Map<String, Object>> frames = new ArrayList<>();
            if (body.get("frames") instanceof List<?> l) {
                for (Object f : l) {
                    if (!(f instanceof Map<?, ?> m)) throw new DspError("frames 항목은 객체여야 합니다.");
                    frames.add(cast(m));
                }
            }
            if (frames.isEmpty()) throw new DspError("frames가 필요합니다.");
            String sensorType = body.get("sensorType") == null ? "ADXL" : String.valueOf(body.get("sensorType"));
            String mode = body.get("mode") == null ? "curves" : String.valueOf(body.get("mode"));
            String device = body.get("device") == null ? "" : String.valueOf(body.get("device"));
            return VibrationEngine.computeFromFrames(sensorType, frames, body.get("options"), mode, device, settings());
        });
    }

    // ---------------------------------------------------------------- 엔진 선택 · 병행 비교
    private Map<String, Object> run(String label, HttpMethod method, String path, Object body, Duration timeout,
                                    Supplier<Map<String, Object>> java) {
        return switch (engine) {
            case JAVA -> javaCall(label, java);
            case COMPUTE -> internal.callCompute(method, path, body, timeout);
            case SHADOW -> shadow(label, method, path, body, timeout, java);
        };
    }

    /** Java 엔진 실행 + 예외를 API 오류로. */
    private Map<String, Object> javaCall(String label, Supplier<Map<String, Object>> java) {
        try {
            return java.get();
        } catch (DspError ex) {
            throw ApiException.badRequest(ex.getMessage());
        } catch (ApiException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            log.error("DSP {} failed", label, ex);
            throw new ApiException(HttpStatus.INTERNAL_SERVER_ERROR, "DSP_ERROR", label + " 계산 오류: " + ex);
        }
    }

    /** compute 값을 응답하고, 같은 입력의 Java 결과와 비교해 차이를 기록한다. Java 쪽 실패는 응답에 영향 없음. */
    private Map<String, Object> shadow(String label, HttpMethod method, String path, Object body, Duration timeout,
                                       Supplier<Map<String, Object>> java) {
        Map<String, Object> primary = null;
        ApiException primaryError = null;
        try {
            primary = internal.callCompute(method, path, body, timeout);
        } catch (ApiException ex) {
            primaryError = ex;
        }
        if (primaryError != null && primaryError.getStatus().is5xxServerError()) {
            // compute 장애·연결 실패는 비교할 기준이 없다(되돌림 경로와 같은 오류를 그대로 응답).
            throw primaryError;
        }
        shadowRuns.incrementAndGet();
        long t0 = System.nanoTime();
        try {
            Map<String, Object> secondary = java.get();
            long ms = (System.nanoTime() - t0) / 1_000_000;
            if (primaryError != null) {
                mismatch(label, List.of("compute 오류인데 Java 정상: " + primaryError.getMessage()));
            } else {
                JsonNode e = mapper.valueToTree(primary);
                JsonNode a = mapper.valueToTree(secondary);
                ResultDiff d = ResultDiff.compare(e, a, SHADOW_IGNORE);
                if (d.same()) {
                    log.debug("DSP shadow {} 일치 ({} numbers, maxRel={}, java {}ms)", label, d.compared(), d.maxRel(), ms);
                } else {
                    mismatch(label, d.diffs());
                }
            }
        } catch (DspError ex) {
            if (primaryError == null) {
                mismatch(label, List.of("Java 오류인데 compute 정상: " + ex.getMessage()));
            } else if (!String.valueOf(primaryError.getMessage()).contains(ex.getMessage())) {
                mismatch(label, List.of("오류 문구 불일치 compute=" + primaryError.getMessage() + " java=" + ex.getMessage()));
            }
        } catch (RuntimeException ex) {
            shadowJavaErrors.incrementAndGet();
            log.warn("DSP shadow {} Java 실행 오류: {}", label, ex.toString(), ex);
        }
        long n = shadowRuns.get();
        if (n % 100 == 0) {
            log.info("DSP shadow 누적: {}", shadowStats());
        }
        if (primaryError != null) throw primaryError;
        return primary;
    }

    private void mismatch(String label, List<String> diffs) {
        shadowMismatches.incrementAndGet();
        log.warn("DSP shadow {} 불일치 {}건: {}", label, diffs.size(), String.join(" | ", diffs.subList(0, Math.min(5, diffs.size()))));
    }

    // ---------------------------------------------------------------- 입력 변환
    @SuppressWarnings("unchecked")
    private static Map<String, Object> cast(Map<?, ?> m) {
        return (Map<String, Object>) m;
    }

    static List<Long> longs(Object raw) {
        List<Long> out = new ArrayList<>();
        if (raw instanceof Collection<?> c) {
            for (Object o : c) {
                if (o instanceof Number n) out.add(n.longValue());
                else if (o != null) out.add(Long.parseLong(String.valueOf(o).strip()));
            }
        }
        return out;
    }

    static List<List<Long>> groupList(Object raw) {
        List<List<Long>> out = new ArrayList<>();
        if (raw instanceof Collection<?> c) {
            for (Object g : c) {
                if (g instanceof Collection<?> gc && !gc.isEmpty()) out.add(longs(gc));
            }
        }
        return out;
    }
}
