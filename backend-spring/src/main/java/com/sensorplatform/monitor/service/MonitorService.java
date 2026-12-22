package com.sensorplatform.monitor.service;

import com.sensorplatform.common.security.AppUserPrincipal;
import com.sensorplatform.user.service.AccessControlService;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 실시간 모니터 스냅샷 조립(REST {@code GET /api/monitor/state}와 WebSocket {@code /ws/monitor} 공용).
 * <ul>
 *   <li>ingestor 메모리 캐시({@code /internal/ingestor/state})를 가져온다. DB 장애 중에도 모니터가 동작한다.</li>
 *   <li>비관리자는 계층형 그룹 허용 MAC만 남긴다(IDOR 차단: 장치 목록·도착 통계·설정·로그·그래프 대상).</li>
 *   <li>진동 최신 프레임은 사용자 보기 옵션으로 그래프를 계산해 {@code latest_vibration_computed}로 붙인다.</li>
 * </ul>
 */
public interface MonitorService {

    /** WebSocket {@code graph} 메시지에 싣는 필드(그래프 대상 MAC의 최신 프레임 관련). */
    public static final List<String> GRAPH_FIELDS = List.of(
            "target", "latest_device", "graph_devices", "latest", "latest_frame", "latest_ultrasonic", "latest_vibration_computed");


    public static String viewKey(AppUserPrincipal user) {
        return "monitor_view." + user.getId();
    }

    /** 보기 옵션에서 뺄 보정 항목. 보정값은 사용자별로 두지 않고 항상 공식 기준(활성 통계 기준)으로 계산한다. */
    Map<String, List<String>> CALIBRATION_KEYS = Map.of(
            "adxl", List.of("g_per_lsb", "correction"),
            "piezo", List.of("vmax", "amax", "sensitivity"));

    /** 보정 항목을 뺀 보기 옵션 사본. 예전에 저장된 보정값도 여기서 걸러진다. */
    static Map<String, Object> withoutCalibration(Map<String, Object> options) {
        Map<String, Object> out = new LinkedHashMap<>(options);
        CALIBRATION_KEYS.forEach((block, keys) -> {
            if (out.get(block) instanceof Map<?, ?> m) {
                Map<Object, Object> copy = new LinkedHashMap<>(m);
                keys.forEach(copy::remove);
                out.put(block, copy);
            }
        });
        return out;
    }


    /** 사용자별 진동 그래프 보기 옵션({@code app_setting.monitor_view.<userId>}). */
    Map<String, Object> viewOptions(AppUserPrincipal user);


    /** 보기 옵션 저장(객체가 아니면 기본값으로 되돌린다). 저장한 옵션을 돌려준다. */
    Map<String, Object> saveViewOptions(AppUserPrincipal user, Object raw);


    /**
     * 사용자에게 보여 줄 스냅샷.
     *
     * @param user    인증 사용자
     * @param reqMac  그래프 대상 MAC(정규화, 빈 값이면 최근 수신 장비). 호출 측에서 접근 권한을 검사했다고 가정.
     * @param allowed 비관리자 허용 MAC({@code null}이면 관리자: 필터 없음)
     */
    Map<String, Object> state(AppUserPrincipal user, String reqMac, Set<String> allowed);


    /**
     * 이미 가져온 ingestor 스냅샷({@code raw}, 호출 측 소유 사본)에 사용자 필터·그래프를 적용한다.
     * WebSocket 허브가 같은 회차에 같은 MAC을 보는 여러 세션에 ingestor 호출 1번을 나눠 쓰기 위한 것이다.
     */
    Map<String, Object> stateFrom(AppUserPrincipal user, String reqMac, Set<String> allowed, Map<String, Object> raw);


    /** 스냅샷에서 그래프 관련 필드만 뽑는다(WebSocket {@code graph}). */
    public static Map<String, Object> graphPart(Map<String, Object> state) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (String k : GRAPH_FIELDS) out.put(k, state.get(k));
        return out;
    }


    Map<String, Object> fetchIngestorState(String mac);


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
