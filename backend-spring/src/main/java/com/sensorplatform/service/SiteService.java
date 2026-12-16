package com.sensorplatform.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sensorplatform.client.InternalApiClient;
import com.sensorplatform.error.ApiException;
import com.sensorplatform.mapper.SiteMapper;
import com.sensorplatform.security.AppUserPrincipal;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.http.HttpMethod;
import org.springframework.stereotype.Service;

/**
 * 현장 현황(평면도, 센서 배치, 실시간 장치 상태, 알림 이벤트) 비즈니스 로직을 담당하는 서비스.
 * <p>
 * 모든 조회·알림 확인 작업에 계층형 그룹 기반 MAC 스코프 필터를 적용하고,
 * Ingestor의 {@code /health/ready}를 조회해 수신기 연결 상태 배지를 함께 제공한다.
 */
@Service
public class SiteService {

    private final SiteMapper siteMapper;
    private final AccessControlService access;
    private final InternalApiClient internalClient;
    private final ObjectMapper mapper;

    /**
     * 현장 현황 서비스를 초기화한다.
     *
     * @param siteMapper     평면도·배치·센서 상태·이벤트 MyBatis 매퍼
     * @param access         사용자별 MAC 접근 제어 서비스
     * @param internalClient Ingestor 헬스 조회용 내부 API 클라이언트
     * @param mapper         JSON 컬럼 역직렬화 매퍼
     */
    public SiteService(
            SiteMapper siteMapper,
            AccessControlService access,
            InternalApiClient internalClient,
            ObjectMapper mapper) {
        this.siteMapper = siteMapper;
        this.access = access;
        this.internalClient = internalClient;
        this.mapper = mapper;
    }

    /**
     * 사용자가 열람할 수 있는 평면도 목록과 센서 배치 좌표를 함께 조회한다.
     * <p>
     * 비관리자는 자신에게 허용된 MAC이 1개 이상 배치된 평면도와 해당 센서 배치만 반환한다.
     *
     * @param user 인증 사용자
     * @return {@code plans}, {@code placements} 맵
     */
    public Map<String, Object> listPlansAndPlacements(AppUserPrincipal user) {
        if (user.isAdmin()) {
            return Map.of(
                "plans", siteMapper.selectAllPlans(),
                "placements", siteMapper.selectAllPlacements()
            );
        }
        Set<String> allowed = access.allowedMacs(user);
        if (allowed.isEmpty()) {
            return Map.of("plans", List.of(), "placements", List.of());
        }
        return Map.of(
            "plans", siteMapper.selectPlansByMacs(allowed),
            "placements", siteMapper.selectPlacementsByMacs(allowed)
        );
    }

    /**
     * 현장 현황 화면용 수신기 배지, 권한 필터링된 센서별 현재 상태 목록, 상태별 집계를 구성한다.
     *
     * @param user 인증 사용자
     * @return {@code receiver}, {@code sensors}, {@code counts} 맵
     */
    public Map<String, Object> buildStatus(AppUserPrincipal user) {
        Map<String, Object> receiver = fetchReceiverBadge();
        Set<String> allowed = user.isAdmin() ? Set.of() : access.allowedMacs(user);
        if (!user.isAdmin() && allowed.isEmpty()) {
            return Map.of("receiver", receiver, "sensors", List.of(), "counts", Map.of("total", 0));
        }

        List<Map<String, Object>> rows = siteMapper.selectSiteStatusSensors(user.isAdmin(), allowed);
        // 각 장치의 JSON 메타 컬럼을 객체로 파싱하고 상태(idle/ok/warn/alarm 등)별 건수를 집계한다.
        Map<String, Integer> byState = new LinkedHashMap<>();
        for (Map<String, Object> r : rows) {
            parseJsonField(r, "kindView");
            parseJsonField(r, "meta");
            parseJsonField(r, "configPayload");
            String st = r.get("state") == null ? "idle" : String.valueOf(r.get("state"));
            r.put("state", st);
            byState.merge(st, 1, Integer::sum);
        }
        Map<String, Object> counts = new LinkedHashMap<>();
        counts.put("total", rows.size());
        counts.put("state", byState);

        return Map.of("receiver", receiver, "sensors", rows, "counts", counts);
    }

    /**
     * 현장 알림 이벤트({@code site_event}) 목록을 권한 스코프 내에서 조회한다.
     *
     * @param user         인증 사용자
     * @param includeAcked 확인 완료된 알림 포함 여부
     * @param limit        최대 조회 건수(1~500으로 클램핑)
     * @param mac          특정 MAC 필터(선택)
     * @return 이벤트 목록
     */
    public List<Map<String, Object>> listEvents(AppUserPrincipal user, boolean includeAcked, int limit, String mac) {
        int safeLimit = Math.max(1, Math.min(500, limit));
        Set<String> allowed = user.isAdmin() ? Set.of() : access.allowedMacs(user);
        if (!user.isAdmin() && allowed.isEmpty()) {
            return List.of();
        }
        String one = mac == null ? "" : mac.trim().toUpperCase();
        // 비관리자가 권한 밖의 MAC으로 필터링하면 빈 목록을 반환해 정보 노출을 차단한다.
        if (!one.isEmpty() && !user.isAdmin() && !allowed.contains(one)) {
            return List.of();
        }
        return siteMapper.selectSiteEvents(user.isAdmin(), allowed, includeAcked, safeLimit, one.isEmpty() ? null : one);
    }

    /**
     * 미확인 현장 알림을 확인(ack) 처리한다(운영자 이상 권한 및 허용 MAC 범위 한정).
     *
     * @param user 인증 사용자
     * @param ids  확인 처리할 이벤트 ID 목록({@code all=false}일 때 필수)
     * @param all  허용 범위 내 전체 미확인 알림 일괄 확인 여부
     * @param note 조치 메모(최대 300자 절단)
     * @return 실제 확인 처리된 건수
     */
    public int ackEvents(AppUserPrincipal user, List<Long> ids, boolean all, String note) {
        access.requireOperatorOrAdmin(user);
        String cleanNote = note == null ? "" : note.trim();
        if (cleanNote.length() > 300) cleanNote = cleanNote.substring(0, 300);

        Set<String> allowed = user.isAdmin() ? Set.of() : access.allowedMacs(user);
        if (!user.isAdmin() && allowed.isEmpty()) {
            return 0;
        }
        if (!all && (ids == null || ids.isEmpty())) {
            throw ApiException.badRequest("확인할 알림 ids 또는 all=true가 필요합니다.");
        }
        return siteMapper.ackSiteEvents(user.getId(), cleanNote, user.isAdmin(), allowed, all, ids);
    }

    /** Ingestor {@code /health/ready}를 짧은 타임아웃(3초)으로 조회해 MQTT 수신기 상태 배지를 만든다. */
    private Map<String, Object> fetchReceiverBadge() {
        try {
            Map<String, Object> r = internalClient.callIngestor(HttpMethod.GET, "/health/ready", null, Duration.ofSeconds(3));
            return Map.of(
                "connected", Boolean.TRUE.equals(r.get("mqtt_connected")),
                "active", Boolean.TRUE.equals(r.get("mqtt_active")),
                "dbOk", Boolean.TRUE.equals(r.get("db_ok"))
            );
        } catch (Exception ex) {
            return Map.of("connected", false, "active", false, "dbOk", false);
        }
    }

    /** 결과 행의 특정 JSON 문자열 필드를 객체로 역직렬화한다(파싱 실패 시 원문 유지). */
    private void parseJsonField(Map<String, Object> row, String key) {
        Object v = row.get(key);
        if (v instanceof String s && !s.isBlank()) {
            try {
                row.put(key, mapper.readValue(s, Object.class));
            } catch (Exception ignored) {
            }
        }
    }
}
