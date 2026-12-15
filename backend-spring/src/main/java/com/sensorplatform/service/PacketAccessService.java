package com.sensorplatform.service;

import com.sensorplatform.error.ApiException;
import com.sensorplatform.mapper.PacketMapper;
import com.sensorplatform.security.AppUserPrincipal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;

/**
 * packetIds 기반 요청의 IDOR 차단.
 *
 * 분석·학습·추론 API는 클라이언트가 보낸 packet.id를 compute-ai에 그대로 넘긴다. 넘기기 전에 id가 모두 존재하는지,
 * 센서 종류가 맞는지, 사용자가 그 패킷의 MAC에 권한이 있는지 확인한다(1건이라도 비허용이면 전체 403).
 */
@Service
public class PacketAccessService {

    public record PacketRef(long id, String mac, String sensorType) {}

    private final PacketMapper packetMapper;
    private final AccessControlService access;

    public PacketAccessService(PacketMapper packetMapper, AccessControlService access) {
        this.packetMapper = packetMapper;
        this.access = access;
    }

    /**
     * @param allowedTypes 허용 센서 종류(null이면 제한 없음)
     * @return 요청 순서대로의 패킷 참조
     */
    public List<PacketRef> requirePackets(AppUserPrincipal user, List<Long> ids, Set<String> allowedTypes, int maxCount) {
        if (ids == null || ids.isEmpty()) {
            throw ApiException.badRequest("packetIds가 필요합니다.");
        }
        if (ids.size() > maxCount) {
            throw ApiException.badRequest("packetIds는 한 번에 최대 " + maxCount + "건입니다.");
        }
        Map<Long, PacketRef> found = new LinkedHashMap<>();
        for (Map<String, Object> r : packetMapper.selectPacketRefsByIds(ids)) {
            long id = ((Number) r.get("id")).longValue();
            found.put(id, new PacketRef(id, String.valueOf(r.get("mac")), String.valueOf(r.get("sensorType"))));
        }
        List<Long> missing = new ArrayList<>();
        List<PacketRef> out = new ArrayList<>();
        for (Long id : ids) {
            PacketRef ref = found.get(id);
            if (ref == null) missing.add(id);
            else out.add(ref);
        }
        if (!missing.isEmpty()) {
            throw ApiException.notFound("패킷을 찾을 수 없습니다: " + missing.subList(0, Math.min(5, missing.size())));
        }
        Set<String> macs = new LinkedHashSet<>();
        for (PacketRef ref : out) {
            if (allowedTypes != null && !allowedTypes.contains(ref.sensorType())) {
                throw ApiException.badRequest("허용되지 않는 센서 종류의 패킷입니다: id=" + ref.id() + " (" + ref.sensorType() + ")");
            }
            macs.add(ref.mac());
        }
        access.requireAllMacAccess(user, macs);
        return out;
    }

    public PacketRef requirePacket(AppUserPrincipal user, long id, Set<String> allowedTypes) {
        return requirePackets(user, List.of(id), allowedTypes, 1).get(0);
    }

    public static Set<String> macsOf(Collection<PacketRef> refs) {
        Set<String> out = new LinkedHashSet<>();
        for (PacketRef r : refs) out.add(r.mac());
        return out;
    }
}
