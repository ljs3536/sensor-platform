package com.sensorplatform.controller;

import com.sensorplatform.security.AppUserPrincipal;
import com.sensorplatform.service.AuditService;
import com.sensorplatform.service.StatExclusionService;
import com.sensorplatform.support.Values;
import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 통계 제외 규칙 API ({@code /api/stats/exclusions}, Phase F).
 * <ul>
 *   <li>GET {@code ?mac=} — 규칙 목록 + 부분 재집계 대기 버킷 수</li>
 *   <li>GET {@code /packet/{id}} — 그 패킷을 통계에서 빼고 있는 규칙</li>
 *   <li>POST — 규칙 등록(기간·단건·ADXL 세트, 센서 이동 초기화는 {@code scope=range, endAt=이동 시각, reason=relocated})</li>
 *   <li>DELETE {@code /{id}} — 규칙 삭제(복원)</li>
 *   <li>POST {@code /api/devices/{mac}/stats-reset} — 센서 이동 초기화 단축 경로({@code {endAt?, memo?}}, endAt 생략 = 지금)</li>
 * </ul>
 */
@RestController
public class StatExclusionController {

    private final StatExclusionService service;
    private final AuditService audit;

    public StatExclusionController(StatExclusionService service, AuditService audit) {
        this.service = service;
        this.audit = audit;
    }

    @GetMapping("/api/stats/exclusions")
    public Map<String, Object> list(@AuthenticationPrincipal AppUserPrincipal user,
                                    @RequestParam(defaultValue = "") String mac) {
        return service.list(user, mac);
    }

    @GetMapping("/api/stats/exclusions/packet/{packetId}")
    public Map<String, Object> forPacket(@AuthenticationPrincipal AppUserPrincipal user, @PathVariable long packetId) {
        List<Map<String, Object>> rules = service.rulesForPacket(user, packetId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("packetId", packetId);
        out.put("excluded", !rules.isEmpty());
        out.put("items", rules);
        return out;
    }

    @PostMapping("/api/stats/exclusions")
    public ResponseEntity<Map<String, Object>> create(@AuthenticationPrincipal AppUserPrincipal user,
                                                      @RequestBody Map<String, Object> body, HttpServletRequest req) {
        Map<String, Object> res = service.create(user, body);
        @SuppressWarnings("unchecked")
        Map<String, Object> rule = (Map<String, Object>) res.get("rule");
        audit.record(user, "STAT_EXCLUSION_ADD", Values.str(rule.get("mac")), auditDetail(rule, res), req);
        return ResponseEntity.status(HttpStatus.CREATED).body(res);
    }

    @DeleteMapping("/api/stats/exclusions/{id}")
    public Map<String, Object> delete(@AuthenticationPrincipal AppUserPrincipal user, @PathVariable long id,
                                      HttpServletRequest req) {
        Map<String, Object> res = service.delete(user, id);
        @SuppressWarnings("unchecked")
        Map<String, Object> rule = (Map<String, Object>) res.get("rule");
        audit.record(user, "STAT_EXCLUSION_DELETE", Values.str(rule.get("mac")), auditDetail(rule, res), req);
        return res;
    }

    /** 센서 이동 초기화: 이동 시각(기본 지금) 이전 데이터를 통계에서 모두 뺀다({@code range, start 없음, relocated}). */
    @PostMapping("/api/devices/{mac}/stats-reset")
    public ResponseEntity<Map<String, Object>> relocate(@AuthenticationPrincipal AppUserPrincipal user, @PathVariable String mac,
                                                        @RequestBody(required = false) Map<String, Object> body,
                                                        HttpServletRequest req) {
        Map<String, Object> in = body == null ? Map.of() : body;
        Map<String, Object> rule = new java.util.HashMap<>();
        rule.put("scope", "range");
        rule.put("mac", mac);
        String endAt = Values.str(in.get("endAt"));
        rule.put("endAt", endAt.isEmpty() ? Values.fmt(java.time.LocalDateTime.now()) : endAt);
        rule.put("reason", "relocated");
        rule.put("memo", in.get("memo"));
        return create(user, rule, req);
    }

    private static Map<String, Object> auditDetail(Map<String, Object> rule, Map<String, Object> res) {
        Map<String, Object> d = new LinkedHashMap<>();
        for (String k : List.of("id", "scope", "startAt", "endAt", "packetId", "setKey", "reason", "memo")) {
            Object v = rule.get(k);
            d.put(k, v instanceof java.time.LocalDateTime t ? Values.fmt(t) : v);
        }
        d.put("buckets", res.get("buckets"));
        return d;
    }
}
