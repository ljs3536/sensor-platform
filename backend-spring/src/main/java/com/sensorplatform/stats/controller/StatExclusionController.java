package com.sensorplatform.stats.controller;

import com.sensorplatform.common.dto.ItemsResponse;
import com.sensorplatform.common.dto.OkResponse;
import com.sensorplatform.common.security.AppUserPrincipal;
import com.sensorplatform.common.support.Values;
import com.sensorplatform.stats.dto.StatExclusionRequest;
import com.sensorplatform.stats.service.StatExclusionService;
import com.sensorplatform.stats.vo.StatExclusionVO;
import com.sensorplatform.system.service.AuditService;
import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDateTime;
import java.util.List;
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

    public StatExclusionController(StatExclusionService service) {
        this.service = service;
    }

    @GetMapping("/api/stats/exclusions")
    public ItemsResponse<StatExclusionVO> list(@AuthenticationPrincipal AppUserPrincipal user,
                                    @RequestParam(defaultValue = "") String mac) {
        return service.list(user, mac);
    }

    @GetMapping("/api/stats/exclusions/packet/{packetId}")
    public ItemsResponse<StatExclusionVO> forPacket(@AuthenticationPrincipal AppUserPrincipal user, @PathVariable long packetId) {
        List<StatExclusionVO> rules = service.rulesForPacket(user, packetId);
        return ItemsResponse.of(rules).with("packetId", packetId).with("excluded", !rules.isEmpty());
    }

    @PostMapping("/api/stats/exclusions")
    public ResponseEntity<OkResponse> create(@AuthenticationPrincipal AppUserPrincipal user,
                                             @RequestBody StatExclusionRequest body, HttpServletRequest req) {
        return ResponseEntity.status(HttpStatus.CREATED).body(service.create(user, body, AuditService.extractIp(req)));
    }

    @DeleteMapping("/api/stats/exclusions/{id}")
    public OkResponse delete(@AuthenticationPrincipal AppUserPrincipal user, @PathVariable long id, HttpServletRequest req) {
        return service.delete(user, id, AuditService.extractIp(req));
    }

    /** 센서 이동 초기화: 이동 시각(기본 지금) 이전 데이터를 통계에서 모두 뺀다({@code range, start 없음, relocated}). */
    @PostMapping("/api/devices/{mac}/stats-reset")
    public ResponseEntity<OkResponse> relocate(@AuthenticationPrincipal AppUserPrincipal user, @PathVariable String mac,
                                               @RequestBody(required = false) StatExclusionRequest body,
                                               HttpServletRequest req) {
        StatExclusionRequest rule = new StatExclusionRequest();
        rule.setScope("range");
        rule.setMac(mac);
        String endAt = body == null ? "" : Values.str(body.getEndAt());
        rule.setEndAt(endAt.isEmpty() ? Values.fmt(LocalDateTime.now()) : endAt);
        rule.setReason("relocated");
        rule.setMemo(body == null ? null : body.getMemo());
        return create(user, rule, req);
    }
}
