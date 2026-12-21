package com.sensorplatform.analysis.service;

import com.sensorplatform.analysis.vo.PacketRefVO;
import com.sensorplatform.common.security.AppUserPrincipal;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * packetIds 기반 요청의 IDOR 차단.
 *
 * 분석·학습·추론 API는 클라이언트가 보낸 {@code packet.id}를 처리하기 전에 모든 ID가 존재하는지,
 * 센서 종류가 맞는지, 사용자가 해당 패킷의 MAC에 권한이 있는지 검증한다(1건이라도 비허용이면 전체 403).
 */
public interface PacketAccessService {

    /**
     * 패킷 ID 목록의 존재 여부, 개수 상한, 허용 센서 종류, 사용자 MAC 권한을 일괄 검증한다.
     *
     * @param user         인증 사용자
     * @param ids          검증할 패킷 ID 목록
     * @param allowedTypes 허용 센서 종류({@code null}이면 제한 없음)
     * @param maxCount     1회 요청당 허용 최대 패킷 건수
     * @return 요청 순서대로의 패킷 참조 목록
     */
    List<PacketRefVO> requirePackets(AppUserPrincipal user, List<Long> ids, Set<String> allowedTypes, int maxCount);

    /** 단일 패킷 ID에 대해 존재·센서종류·MAC 접근 권한을 검증한다. */
    PacketRefVO requirePacket(AppUserPrincipal user, long id, Set<String> allowedTypes);

    /** 검증된 패킷 참조 컬렉션에서 중복 없는 MAC 집합을 추출한다(감사 로그 기록용). */
    public static Set<String> macsOf(Collection<PacketRefVO> refs) {
        Set<String> out = new LinkedHashSet<>();
        for (PacketRefVO r : refs) out.add(r.getMac());
        return out;
    }
}
