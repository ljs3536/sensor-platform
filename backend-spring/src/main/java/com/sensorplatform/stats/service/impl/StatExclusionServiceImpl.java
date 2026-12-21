package com.sensorplatform.stats.service.impl;

import com.sensorplatform.analysis.service.PacketAccessService;
import com.sensorplatform.common.dto.ItemsResponse;
import com.sensorplatform.common.dto.OkResponse;
import com.sensorplatform.common.error.ApiException;
import com.sensorplatform.common.security.AppUserPrincipal;
import com.sensorplatform.common.support.Values;
import com.sensorplatform.stats.dto.StatExclusionRequest;
import com.sensorplatform.stats.job.StatsJob;
import com.sensorplatform.stats.mapper.StatExclusionMapper;
import com.sensorplatform.stats.service.StatExclusionService;
import com.sensorplatform.stats.vo.StatExclusionVO;
import com.sensorplatform.system.service.AuditService;
import com.sensorplatform.user.service.AccessControlService;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/** {@link StatExclusionService} 구현. */
@Service("statExclusionService")
public class StatExclusionServiceImpl implements StatExclusionService {
    private static final Set<String> STAT_TYPES = Set.of("ULTRASONIC", "ADXL", "PIEZO");
    private static final int LIST_LIMIT = 500;

    private final StatExclusionMapper mapper;
    private final AccessControlService access;
    private final PacketAccessService packets;
    private final StatsJob statsJob;
    private final TransactionTemplate tx;
    private final AuditService audit;

    public StatExclusionServiceImpl(StatExclusionMapper mapper, AccessControlService access, PacketAccessService packets,
                                StatsJob statsJob, TransactionTemplate tx, AuditService audit) {
        this.mapper = mapper;
        this.access = access;
        this.packets = packets;
        this.statsJob = statsJob;
        this.tx = tx;
        this.audit = audit;
    }

    /** 규칙 목록(권한 범위)과 처리 대기 중인 부분 재집계 버킷 수. */
    @Override
    public ItemsResponse<StatExclusionVO> list(AppUserPrincipal user, String mac) {
        String norm = "";
        if (mac != null && !mac.isBlank()) {
            norm = Values.requireMac(mac);
            access.requireMacAccess(user, norm);
        }
        List<StatExclusionVO> items = mapper.selectExclusions(norm, user.isAdmin(),
            user.isAdmin() ? Set.of() : access.allowedMacs(user), LIST_LIMIT);
        return ItemsResponse.of(items).with("pendingBuckets", statsJob.pendingRecompute());
    }

    /** 패킷 1건을 통계에서 빼고 있는 규칙들(분석 화면 토글 상태). */
    @Override
    public List<StatExclusionVO> rulesForPacket(AppUserPrincipal user, long packetId) {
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
    @Override
    public OkResponse create(AppUserPrincipal user, StatExclusionRequest body, String ip) {
        access.requireOperatorOrAdmin(user);
        String scope = Values.str(body.getScope()).toLowerCase(Locale.ROOT);
        if (scope.isEmpty()) scope = "range";
        if (!SCOPES.contains(scope)) throw ApiException.badRequest("scope는 range, packet, set 중 하나입니다.");
        String reason = Values.str(body.getReason()).toLowerCase(Locale.ROOT);
        if (reason.isEmpty()) reason = "anomaly";
        if (!REASONS.contains(reason)) throw ApiException.badRequest("reason은 anomaly, maintenance, relocated, other 중 하나입니다.");
        String memo = Values.str(body.getMemo());
        if (memo.length() > 255) throw ApiException.badRequest("메모는 255자 이하여야 합니다.");

        StatExclusionVO rule = new StatExclusionVO();
        rule.setScope(scope);
        rule.setReason(reason);
        rule.setMemo(memo);
        rule.setCreatedBy(user.getId());
        String mac;
        switch (scope) {
            case "packet" -> {
                Long pid = Values.optLong(body.getPacketId(), "packetId");
                if (pid == null) throw ApiException.badRequest("packetId가 필요합니다.");
                mac = packets.requirePacket(user, pid, STAT_TYPES).getMac();
                rule.setPacketId(pid);
            }
            case "set" -> {
                mac = Values.requireMac(body.getMac());
                access.requireMacAccess(user, mac);
                String setKey = Values.str(body.getSetKey());
                if (setKey.isEmpty() || setKey.length() > 80) throw ApiException.badRequest("setKey(ADXL 세트 키)가 필요합니다.");
                rule.setSetKey(setKey);
            }
            default -> {
                mac = Values.requireMac(body.getMac());
                access.requireMacAccess(user, mac);
                String start = Values.dateParam(Values.str(body.getStartAt()), false, "startAt");
                String end = Values.dateParam(Values.str(body.getEndAt()), false, "endAt");
                if ((start != null && Values.toLdt(start) == null) || (end != null && Values.toLdt(end) == null)) {
                    throw ApiException.badRequest("시작·끝 시각이 올바른 날짜가 아닙니다.");
                }
                if (start == null && end == null) {
                    throw ApiException.badRequest("기간 제외는 시작·끝 중 하나 이상이 필요합니다(센서 이동 초기화는 끝 = 이동 시각).");
                }
                if (start != null && end != null && !Values.toLdt(start).isBefore(Values.toLdt(end))) {
                    throw ApiException.badRequest("끝 시각은 시작 시각보다 뒤여야 합니다.");
                }
                rule.setStartAt(toDate(start));
                rule.setEndAt(toDate(end));
            }
        }
        rule.setMac(mac);

        long targets = mapper.countTargetPackets(rule);
        if (!"range".equals(scope) && targets == 0) {
            throw ApiException.badRequest("이 장치에서 제외할 대상 패킷을 찾지 못했습니다.");
        }
        if (!"range".equals(scope)) {
            Long dup = mapper.findSameTarget(mac, scope, rule.getPacketId(), rule.getSetKey());
            if (dup != null) throw ApiException.conflict("DUPLICATE_EXCLUSION", "이미 통계에서 제외된 대상입니다(규칙 #" + dup + ").");
        }
        Integer buckets = tx.execute(st -> {
            mapper.insertExclusion(rule);
            return mapper.enqueueForRule(rule);
        });
        statsJob.requestRecomputeAsync();
        StatExclusionVO saved = mapper.findExclusion(rule.getId());
        writeAudit(user, "STAT_EXCLUSION_ADD", saved, buckets, ip);
        return OkResponse.success().with("id", saved.getId()).with("rule", saved).with("targetPackets", targets)
            .with("buckets", buckets == null ? 0 : buckets);
    }

    /** 규칙 삭제(복원). 규칙이 걸려 있던 버킷을 다시 계산해 원래 통계로 되돌린다. */
    @Override
    public OkResponse delete(AppUserPrincipal user, long id, String ip) {
        access.requireOperatorOrAdmin(user);
        StatExclusionVO rule = mapper.findExclusion(id);
        if (rule == null) throw ApiException.notFound("통계 제외 규칙이 없습니다: " + id);
        access.requireMacAccess(user, rule.getMac());
        Integer buckets = tx.execute(st -> {
            int n = mapper.enqueueForRule(rule);
            mapper.deleteExclusion(id);
            return n;
        });
        statsJob.requestRecomputeAsync();
        writeAudit(user, "STAT_EXCLUSION_DELETE", rule, buckets, ip);
        return OkResponse.success().with("id", id).with("rule", rule).with("buckets", buckets == null ? 0 : buckets);
    }

    private static Date toDate(String dateTime) {
        LocalDateTime t = Values.toLdt(dateTime);
        return t == null ? null : Date.from(t.atZone(ZoneId.systemDefault()).toInstant());
    }

    /** 규칙 등록·삭제 감사 로그 */
    private void writeAudit(AppUserPrincipal user, String action, StatExclusionVO rule, Integer buckets, String ip) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("id", rule.getId());
        d.put("scope", rule.getScope());
        d.put("startAt", rule.getStartAt());
        d.put("endAt", rule.getEndAt());
        d.put("packetId", rule.getPacketId());
        d.put("setKey", rule.getSetKey());
        d.put("reason", rule.getReason());
        d.put("memo", rule.getMemo());
        d.put("buckets", buckets == null ? 0 : buckets);
        audit.record(user.getId(), user.getUsername(), action, rule.getMac(), d, ip);
    }
}
