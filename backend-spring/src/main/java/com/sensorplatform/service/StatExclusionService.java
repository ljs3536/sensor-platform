package com.sensorplatform.service;

import com.sensorplatform.error.ApiException;
import com.sensorplatform.jobs.stats.StatsJob;
import com.sensorplatform.mapper.StatExclusionMapper;
import com.sensorplatform.security.AppUserPrincipal;
import com.sensorplatform.support.Values;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 통계 제외 규칙(Phase F, 통합-설계-보완사항 6장).
 * <p>
 * 원본 {@code packet}은 건드리지 않고 {@code stat_exclusion}에 규칙만 둔다. 규칙을 넣거나 지우면 그 규칙이 걸리는
 * {@code (mac, sensor_type, 시)} 버킷을 {@code stat_recompute} 대기열에 넣고(같은 트랜잭션), 커밋 뒤
 * {@link StatsJob#requestRecomputeAsync()}로 그 버킷만 다시 계산한다(진동은 활성 통계 기준). 다른 프로세스가
 * 통계 작업을 맡는 구성이어도 대기열은 다음 통계 주기에 처리된다.
 */
@Service
public class StatExclusionService {

    public static final Set<String> SCOPES = Set.of("range", "packet", "set");
    public static final Set<String> REASONS = Set.of("anomaly", "maintenance", "relocated", "other");
    private static final Set<String> STAT_TYPES = Set.of("ULTRASONIC", "ADXL", "PIEZO");
    private static final int LIST_LIMIT = 500;

    private final StatExclusionMapper mapper;
    private final AccessControlService access;
    private final PacketAccessService packets;
    private final StatsJob statsJob;
    private final TransactionTemplate tx;

    public StatExclusionService(StatExclusionMapper mapper, AccessControlService access, PacketAccessService packets,
                                StatsJob statsJob, TransactionTemplate tx) {
        this.mapper = mapper;
        this.access = access;
        this.packets = packets;
        this.statsJob = statsJob;
        this.tx = tx;
    }

    /** 규칙 목록(권한 범위)과 처리 대기 중인 부분 재집계 버킷 수. */
    public Map<String, Object> list(AppUserPrincipal user, String mac) {
        String norm = "";
        if (mac != null && !mac.isBlank()) {
            norm = Values.requireMac(mac);
            access.requireMacAccess(user, norm);
        }
        List<Map<String, Object>> items = mapper.selectExclusions(norm, user.isAdmin(),
            user.isAdmin() ? Set.of() : access.allowedMacs(user), LIST_LIMIT);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("pendingBuckets", statsJob.pendingRecompute());
        return out;
    }

    /** 패킷 1건을 통계에서 빼고 있는 규칙들(분석 화면 토글 상태). */
    public List<Map<String, Object>> rulesForPacket(AppUserPrincipal user, long packetId) {
        packets.requirePacket(user, packetId, STAT_TYPES);
        return mapper.selectRulesForPacket(packetId);
    }

    /**
     * 규칙 등록(운영자 이상).
     * <ul>
     *   <li>{@code range}: {@code mac}, {@code startAt}·{@code endAt} 중 하나 이상(구간 [start, end), 비우면 처음부터/이후 계속)</li>
     *   <li>{@code packet}: {@code packetId}(MAC은 패킷에서)</li>
     *   <li>{@code set}: {@code mac}, {@code setKey}(ADXL X·Y·Z 세트)</li>
     * </ul>
     */
    public Map<String, Object> create(AppUserPrincipal user, Map<String, Object> body) {
        access.requireOperatorOrAdmin(user);
        String scope = Values.str(body.get("scope")).toLowerCase(Locale.ROOT);
        if (scope.isEmpty()) scope = "range";
        if (!SCOPES.contains(scope)) throw ApiException.badRequest("scope는 range, packet, set 중 하나입니다.");
        String reason = Values.str(body.get("reason")).toLowerCase(Locale.ROOT);
        if (reason.isEmpty()) reason = "anomaly";
        if (!REASONS.contains(reason)) throw ApiException.badRequest("reason은 anomaly, maintenance, relocated, other 중 하나입니다.");
        String memo = Values.str(body.get("memo"));
        if (memo.length() > 255) throw ApiException.badRequest("메모는 255자 이하여야 합니다.");

        Map<String, Object> rule = new HashMap<>();
        rule.put("scope", scope);
        rule.put("reason", reason);
        rule.put("memo", memo);
        rule.put("createdBy", user.getId());
        rule.put("startAt", null);
        rule.put("endAt", null);
        rule.put("packetId", null);
        rule.put("setKey", null);
        String mac;
        switch (scope) {
            case "packet" -> {
                Long pid = Values.optLong(body.get("packetId"), "packetId");
                if (pid == null) throw ApiException.badRequest("packetId가 필요합니다.");
                mac = packets.requirePacket(user, pid, STAT_TYPES).mac();
                rule.put("packetId", pid);
            }
            case "set" -> {
                mac = Values.requireMac(body.get("mac"));
                access.requireMacAccess(user, mac);
                String setKey = Values.str(body.get("setKey"));
                if (setKey.isEmpty() || setKey.length() > 80) throw ApiException.badRequest("setKey(ADXL 세트 키)가 필요합니다.");
                rule.put("setKey", setKey);
            }
            default -> {
                mac = Values.requireMac(body.get("mac"));
                access.requireMacAccess(user, mac);
                String start = Values.dateParam(Values.str(body.get("startAt")), false, "startAt");
                String end = Values.dateParam(Values.str(body.get("endAt")), false, "endAt");
                if ((start != null && Values.toLdt(start) == null) || (end != null && Values.toLdt(end) == null)) {
                    throw ApiException.badRequest("시작·끝 시각이 올바른 날짜가 아닙니다.");
                }
                if (start == null && end == null) {
                    throw ApiException.badRequest("기간 제외는 시작·끝 중 하나 이상이 필요합니다(센서 이동 초기화는 끝 = 이동 시각).");
                }
                if (start != null && end != null && !Values.toLdt(start).isBefore(Values.toLdt(end))) {
                    throw ApiException.badRequest("끝 시각은 시작 시각보다 뒤여야 합니다.");
                }
                rule.put("startAt", start);
                rule.put("endAt", end);
            }
        }
        rule.put("mac", mac);

        long targets = mapper.countTargetPackets(rule);
        if (!"range".equals(scope) && targets == 0) {
            throw ApiException.badRequest("이 장치에서 제외할 대상 패킷을 찾지 못했습니다.");
        }
        if (!"range".equals(scope)) {
            Long dup = mapper.findSameTarget(mac, scope, (Long) rule.get("packetId"), (String) rule.get("setKey"));
            if (dup != null) throw ApiException.conflict("DUPLICATE_EXCLUSION", "이미 통계에서 제외된 대상입니다(규칙 #" + dup + ").");
        }
        Integer buckets = tx.execute(st -> {
            mapper.insertExclusion(rule);
            return mapper.enqueueForRule(rule);
        });
        statsJob.requestRecomputeAsync();
        long id = ((Number) rule.get("id")).longValue();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("id", id);
        out.put("rule", mapper.findExclusion(id));
        out.put("targetPackets", targets);
        out.put("buckets", buckets == null ? 0 : buckets);
        return out;
    }

    /** 규칙 삭제(복원). 규칙이 걸려 있던 버킷을 다시 계산해 원래 통계로 되돌린다. */
    public Map<String, Object> delete(AppUserPrincipal user, long id) {
        access.requireOperatorOrAdmin(user);
        Map<String, Object> rule = mapper.findExclusion(id);
        if (rule == null) throw ApiException.notFound("통계 제외 규칙이 없습니다: " + id);
        access.requireMacAccess(user, Values.str(rule.get("mac")));
        Map<String, Object> p = new HashMap<>(rule);
        p.put("startAt", rule.get("startAt") == null ? null : Values.fmt(Values.toLdt(rule.get("startAt"))));
        p.put("endAt", rule.get("endAt") == null ? null : Values.fmt(Values.toLdt(rule.get("endAt"))));
        Integer buckets = tx.execute(st -> {
            int n = mapper.enqueueForRule(p);
            mapper.deleteExclusion(id);
            return n;
        });
        statsJob.requestRecomputeAsync();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("id", id);
        out.put("rule", rule);
        out.put("buckets", buckets == null ? 0 : buckets);
        return out;
    }
}
