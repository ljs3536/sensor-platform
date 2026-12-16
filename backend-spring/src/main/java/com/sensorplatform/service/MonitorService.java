package com.sensorplatform.service;

import com.sensorplatform.client.InternalApiClient;
import com.sensorplatform.dsp.Decode;
import com.sensorplatform.dsp.Py;
import com.sensorplatform.dsp.UltrasonicDb;
import com.sensorplatform.dsp.ViewPack;
import com.sensorplatform.security.AppUserPrincipal;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.http.HttpMethod;
import org.springframework.stereotype.Service;

/**
 * 실시간 모니터 스냅샷 조립(REST {@code GET /api/monitor/state}와 WebSocket {@code /ws/monitor} 공용).
 * <ul>
 *   <li>ingestor 메모리 캐시({@code /internal/ingestor/state})를 가져온다. DB 장애 중에도 모니터가 동작한다.</li>
 *   <li>비관리자는 계층형 그룹 허용 MAC만 남긴다(IDOR 차단: 장치 목록·도착 통계·설정·로그·그래프 대상).</li>
 *   <li>진동 최신 프레임은 사용자 보기 옵션으로 그래프를 계산해 {@code latest_vibration_computed}로 붙인다.</li>
 * </ul>
 */
@Service
public class MonitorService {

    private static final int MAX_FRAME_CACHE = 128;
    /** WebSocket {@code graph} 메시지에 싣는 필드(그래프 대상 MAC의 최신 프레임 관련). */
    public static final List<String> GRAPH_FIELDS = List.of(
            "target", "latest_device", "graph_devices", "latest", "latest_frame", "latest_ultrasonic", "latest_vibration_computed");

    private final InternalApiClient internal;
    private final SettingStore settings;
    private final VibrationFrameGraph vibrationGraph;
    private final Map<String, Map<String, Object>> vibeFrameCache = new ConcurrentHashMap<>();

    public MonitorService(InternalApiClient internal, SettingStore settings, VibrationFrameGraph vibrationGraph) {
        this.internal = internal;
        this.settings = settings;
        this.vibrationGraph = vibrationGraph;
    }

    public static String viewKey(AppUserPrincipal user) {
        return "monitor_view." + user.getId();
    }

    /** 사용자별 진동 그래프 보기 옵션({@code app_setting.monitor_view.<userId>}). */
    public Map<String, Object> viewOptions(AppUserPrincipal user) {
        Map<String, Object> saved = settings.getMap(viewKey(user));
        return saved == null ? Map.of() : saved;
    }

    /**
     * 사용자에게 보여 줄 스냅샷.
     *
     * @param user    인증 사용자
     * @param reqMac  그래프 대상 MAC(정규화, 빈 값이면 최근 수신 장비). 호출 측에서 접근 권한을 검사했다고 가정.
     * @param allowed 비관리자 허용 MAC({@code null}이면 관리자: 필터 없음)
     */
    public Map<String, Object> state(AppUserPrincipal user, String reqMac, Set<String> allowed) {
        return stateFrom(user, reqMac, allowed, fetchIngestorState(reqMac));
    }

    /**
     * 이미 가져온 ingestor 스냅샷({@code raw}, 호출 측 소유 사본)에 사용자 필터·그래프를 적용한다.
     * WebSocket 허브가 같은 회차에 같은 MAC을 보는 여러 세션에 ingestor 호출 1번을 나눠 쓰기 위한 것이다.
     */
    public Map<String, Object> stateFrom(AppUserPrincipal user, String reqMac, Set<String> allowed, Map<String, Object> raw) {
        Map<String, Object> state = raw;
        if (allowed != null) {
            state = filterStateForUser(state, allowed, reqMac);
        }
        attachUltrasonicGraph(state);
        attachVibrationGraph(state, viewOptions(user));
        return state;
    }

    /** 스냅샷에서 그래프 관련 필드만 뽑는다(WebSocket {@code graph}). */
    public static Map<String, Object> graphPart(Map<String, Object> state) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (String k : GRAPH_FIELDS) out.put(k, state.get(k));
        return out;
    }

    public Map<String, Object> fetchIngestorState(String mac) {
        String path = mac.isEmpty()
                ? "/internal/ingestor/state"
                : "/internal/ingestor/state?device=" + URLEncoder.encode(mac, StandardCharsets.UTF_8);
        return new LinkedHashMap<>(internal.callIngestor(HttpMethod.GET, path, null, Duration.ofSeconds(5)));
    }

    /** 비관리자 사용자의 허용 MAC 범위로 스냅샷을 좁힌다. 현재 그래프 대상이 범위 밖이면 범위 안 장비로 다시 조회한다. */
    Map<String, Object> filterStateForUser(Map<String, Object> state, Set<String> allowed, String reqMac) {
        List<String> filteredGraph = filterList(state.get("graph_devices"), allowed);
        String currentTarget = AccessControlService.normalizeMac(String.valueOf(state.getOrDefault("target", "")));
        if (!currentTarget.isEmpty() && !allowed.contains(currentTarget)) {
            if (!filteredGraph.isEmpty() && reqMac.isEmpty()) {
                state = fetchIngestorState(filteredGraph.get(0));
            } else {
                state.put("target", "");
                state.put("latest", null);
                state.put("latest_frame", null);
                state.put("latest_ultrasonic", null);
            }
        }
        state.put("devices", filterList(state.get("devices"), allowed));
        state.put("graph_devices", filterList(state.get("graph_devices"), allowed));
        String latestDev = AccessControlService.normalizeMac(String.valueOf(state.getOrDefault("latest_device", "")));
        if (!latestDev.isEmpty() && !allowed.contains(latestDev)) {
            state.put("latest_device", filteredGraph.isEmpty() ? "" : filteredGraph.get(0));
        }
        state.put("arrivals", filterMapByMac(state.get("arrivals"), allowed));
        state.put("configs", filterMapByMac(state.get("configs"), allowed));
        state.put("config_times", filterMapByMac(state.get("config_times"), allowed));
        state.put("retain_state", filterMapByMac(state.get("retain_state"), allowed));
        state.put("collect_pending", filterMapByMac(state.get("collect_pending"), allowed));
        state.put("names", filterMapByMac(state.get("names"), allowed));

        Object logsObj = state.get("logs");
        if (logsObj instanceof List<?> rawLogs) {
            List<Object> kept = new ArrayList<>();
            for (Object item : rawLogs) {
                if (item instanceof Map<?, ?> logEntry) {
                    String m = AccessControlService.normalizeMac(
                            logEntry.get("mac") == null ? "" : String.valueOf(logEntry.get("mac")));
                    if (m.isEmpty() || allowed.contains(m)) kept.add(item);
                }
            }
            state.put("logs", kept);
        }
        return state;
    }

    /**
     * Phase D3/D4: ingestor가 원시 초음파 HEX({@code sensor_data_hex})만 넘긴 경우 Java DSP({@link Decode}·{@link UltrasonicDb}·{@link ViewPack})로
     * 모니터 그래프({@code x}, {@code y}, {@code db_y}, {@code db_formula})를 구성한다.
     * 이미 {@code x}/{@code y}/{@code db_y}가 계산되어 있으면 그대로 유지하되, {@code sensor_data_hex}가 있으면 최신 DB dB 보정을 항상 적용한다.
     */
    private void attachUltrasonicGraph(Map<String, Object> state) {
        Object luObj = state.get("latest_ultrasonic");
        if (!(luObj instanceof Map<?, ?> luMap)) return;
        Object rawHex = luMap.get("sensor_data_hex");
        if (rawHex == null || String.valueOf(rawHex).isBlank()) return;
        try {
            Decode.Ultra u = Decode.decodeUltrasonicHex(rawHex);
            UltrasonicDb.Config cfg = loadUltrasonicConfigSafe();
            double[] freq = u.freqKhz();
            double[] amp = u.amp();
            int[] idx = ViewPack.envelopeIndex(amp);
            double[] level = UltrasonicDb.toDbSpl(freq, amp, cfg);
            List<Double> dbY = new ArrayList<>(idx.length);
            for (int i : idx) {
                double v = level[i];
                dbY.add(Double.isFinite(v) ? Py.round(v, 6) : null);
            }
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("kind", "ultrasonic");
            view.put("x", ViewPack.take(freq, idx, true));
            view.put("y", ViewPack.take(amp, idx, false));
            view.put("db_y", dbY);
            view.put("x_label", "Frequency (kHz)");
            view.put("y_label", "FFT 크기 M (센서 원본)");
            view.put("db_label", UltrasonicDb.UNIT_LABEL);
            view.put("db_formula", UltrasonicDb.describe(cfg));
            view.put("received_at", luMap.get("received_at"));
            boolean latestWasUltra = state.get("latest") == luObj
                || (state.get("latest") instanceof Map<?, ?> lm && "ultrasonic".equals(lm.get("kind")));
            state.put("latest_ultrasonic", view);
            if (latestWasUltra) {
                state.put("latest", view);
            }
        } catch (Exception ignored) {
            // 디코드 실패 시 기존 값을 유지한다.
        }
    }

    private UltrasonicDb.Config loadUltrasonicConfigSafe() {
        try {
            Map<String, Object> saved = settings.getMap(UltrasonicDb.SETTING_KEY);
            return saved == null ? UltrasonicDb.defaultConfig() : UltrasonicDb.clean(saved);
        } catch (Exception ignored) {
            return UltrasonicDb.defaultConfig();
        }
    }

    /** 최신 진동 프레임을 보기 옵션으로 계산한 그래프를 붙인다(같은 프레임·옵션은 캐시 재사용). 실패하면 붙이지 않는다. */
    private void attachVibrationGraph(Map<String, Object> state, Map<String, Object> options) {
        Object lfObj = state.get("latest_frame");
        if (!(lfObj instanceof Map<?, ?> lfMap)) return;
        Object frames = lfMap.get("frames");
        if (!(frames instanceof List<?> list) || list.isEmpty()) return;

        String target = AccessControlService.normalizeMac(String.valueOf(state.getOrDefault("target", "")));
        String receivedAt = String.valueOf(lfMap.get("received_at") != null ? lfMap.get("received_at") : "");
        String cacheKey = target + "|" + receivedAt + "|" + settings.toJson(options);

        Map<String, Object> computed = vibeFrameCache.get(cacheKey);
        if (computed == null) {
            try {
                Object sensorType = lfMap.get("sensorType") != null ? lfMap.get("sensorType") : "ADXL";
                computed = vibrationGraph.curves(target, String.valueOf(sensorType), frames, options);
                if (vibeFrameCache.size() >= MAX_FRAME_CACHE) vibeFrameCache.clear();
                vibeFrameCache.put(cacheKey, computed);
            } catch (Exception ignored) {
                return;
            }
        }
        state.put("latest_vibration_computed", computed);
    }

    public static List<String> filterList(Object raw, Set<String> allowed) {
        List<String> out = new ArrayList<>();
        if (raw instanceof List<?> items) {
            for (Object item : items) {
                String m = AccessControlService.normalizeMac(item == null ? "" : String.valueOf(item));
                if (allowed.contains(m)) out.add(m);
            }
        }
        return out;
    }

    public static Map<String, Object> filterMapByMac(Object raw, Set<String> allowed) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (raw instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> e : map.entrySet()) {
                String m = AccessControlService.normalizeMac(e.getKey() == null ? "" : String.valueOf(e.getKey()));
                if (allowed.contains(m)) out.put(m, e.getValue());
            }
        }
        return out;
    }
}
