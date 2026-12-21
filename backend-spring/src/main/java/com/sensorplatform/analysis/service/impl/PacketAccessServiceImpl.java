package com.sensorplatform.analysis.service.impl;

import com.sensorplatform.analysis.mapper.PacketMapper;
import com.sensorplatform.analysis.service.PacketAccessService;
import com.sensorplatform.analysis.vo.PacketRefVO;
import com.sensorplatform.common.error.ApiException;
import com.sensorplatform.common.security.AppUserPrincipal;
import com.sensorplatform.user.service.AccessControlService;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;

/** {@link PacketAccessService} 구현. */
@Service("packetAccessService")
public class PacketAccessServiceImpl implements PacketAccessService {

    private final PacketMapper packetMapper;
    private final AccessControlService access;

    /**
     * 패킷 접근 검증 서비스를 초기화한다.
     *
     * @param packetMapper 패킷 메타데이터 조회 매퍼
     * @param access       사용자별 MAC 접근 제어 서비스
     */
    public PacketAccessServiceImpl(PacketMapper packetMapper, AccessControlService access) {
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
    @Override
    public List<PacketRefVO> requirePackets(AppUserPrincipal user, List<Long> ids, Set<String> allowedTypes, int maxCount) {
        if (ids == null || ids.isEmpty()) {
            throw ApiException.badRequest("packetIds가 필요합니다.");
        }
        if (ids.size() > maxCount) {
            throw ApiException.badRequest("packetIds는 한 번에 최대 " + maxCount + "건입니다.");
        }
        // DB에서 요청 ID들에 해당하는 패킷(id, mac, sensor_type)을 한 번에 조회한다.
        Map<Long, PacketRefVO> found = new LinkedHashMap<>();
        for (PacketRefVO r : packetMapper.selectPacketRefsByIds(ids)) {
            found.put(r.getId(), r);
        }
        // 요청 순서를 유지하면서 누락된 패킷 ID가 있는지 확인한다.
        List<Long> missing = new ArrayList<>();
        List<PacketRefVO> out = new ArrayList<>();
        for (Long id : ids) {
            PacketRefVO ref = found.get(id);
            if (ref == null) missing.add(id);
            else out.add(ref);
        }
        if (!missing.isEmpty()) {
            throw ApiException.notFound("패킷을 찾을 수 없습니다: " + missing.subList(0, Math.min(5, missing.size())));
        }
        // 센서 종류 제한을 검증하고 관련 MAC 집합을 수집해 IDOR(비허용 MAC)를 일괄 차단한다.
        Set<String> macs = new LinkedHashSet<>();
        for (PacketRefVO ref : out) {
            if (allowedTypes != null && !allowedTypes.contains(ref.getSensorType())) {
                throw ApiException.badRequest("허용되지 않는 센서 종류의 패킷입니다: id=" + ref.getId() + " (" + ref.getSensorType() + ")");
            }
            macs.add(ref.getMac());
        }
        access.requireAllMacAccess(user, macs);
        return out;
    }

    /** 단일 패킷 ID에 대해 존재·센서종류·MAC 접근 권한을 검증한다. */
    @Override
    public PacketRefVO requirePacket(AppUserPrincipal user, long id, Set<String> allowedTypes) {
        return requirePackets(user, List.of(id), allowedTypes, 1).get(0);
    }
}
