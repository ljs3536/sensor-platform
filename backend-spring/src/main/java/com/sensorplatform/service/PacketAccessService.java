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

    /**
     * 검증을 통과한 패킷의 최소 식별 정보(ID·MAC·센서 종류) 레코드.
     *
     * @param id         패킷 ID
     * @param mac        소속 장치 MAC 주소
     * @param sensorType 센서 종류(ADXL/PIEZO/ULTRASONIC 등)
     */
    public record PacketRef(long id, String mac, String sensorType) {}

    private final PacketMapper packetMapper;
    private final AccessControlService access;

    /**
     * 패킷 접근 검증 서비스를 초기화한다.
     *
     * @param packetMapper 패킷 메타데이터 조회 매퍼
     * @param access       사용자별 MAC 접근 제어 서비스
     */
    public PacketAccessService(PacketMapper packetMapper, AccessControlService access) {
        this.packetMapper = packetMapper;
        this.access = access;
    }

    /**
     * 패킷 ID 목록의 존재 여부, 개수 상한, 허용 센서 종류, 사용자 MAC 권한을 일괄 검증한다.
     *
     * @param user         인증 사용자
     * @param ids          검증할 패킷 ID 목록
     * @param allowedTypes 허용 센서 종류({@code null}이면 제한 없음)
     * @param maxCount     1회 요청당 허용 최대 패킷 건수
     * @return 요청 순서대로의 패킷 참조 목록
     */
    public List<PacketRef> requirePackets(AppUserPrincipal user, List<Long> ids, Set<String> allowedTypes, int maxCount) {
        if (ids == null || ids.isEmpty()) {
            throw ApiException.badRequest("packetIds가 필요합니다.");
        }
        if (ids.size() > maxCount) {
            throw ApiException.badRequest("packetIds는 한 번에 최대 " + maxCount + "건입니다.");
        }
        // DB에서 요청 ID들에 해당하는 패킷(id, mac, sensor_type)을 한 번에 조회한다.
        Map<Long, PacketRef> found = new LinkedHashMap<>();
        for (Map<String, Object> r : packetMapper.selectPacketRefsByIds(ids)) {
            long id = ((Number) r.get("id")).longValue();
            found.put(id, new PacketRef(id, String.valueOf(r.get("mac")), String.valueOf(r.get("sensorType"))));
        }
        // 요청 순서를 유지하면서 누락된 패킷 ID가 있는지 확인한다.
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
        // 센서 종류 제한을 검증하고 관련 MAC 집합을 수집해 IDOR(비허용 MAC)를 일괄 차단한다.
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

    /** 단일 패킷 ID에 대해 존재·센서종류·MAC 접근 권한을 검증한다. */
    public PacketRef requirePacket(AppUserPrincipal user, long id, Set<String> allowedTypes) {
        return requirePackets(user, List.of(id), allowedTypes, 1).get(0);
    }

    /** 검증된 패킷 참조 컬렉션에서 중복 없는 MAC 집합을 추출한다(감사 로그 기록용). */
    public static Set<String> macsOf(Collection<PacketRef> refs) {
        Set<String> out = new LinkedHashSet<>();
        for (PacketRef r : refs) out.add(r.mac());
        return out;
    }
}
