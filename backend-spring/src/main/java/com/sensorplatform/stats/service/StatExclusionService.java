package com.sensorplatform.stats.service;

import com.sensorplatform.common.dto.ItemsResponse;
import com.sensorplatform.common.dto.OkResponse;
import com.sensorplatform.common.security.AppUserPrincipal;
import com.sensorplatform.stats.dto.StatExclusionRequest;
import com.sensorplatform.stats.job.StatsJob;
import com.sensorplatform.stats.vo.StatExclusionVO;
import java.util.List;
import java.util.Set;

/**
 * 통계 제외 규칙(Phase F, 통합-설계-보완사항 6장).
 * <p>
 * 원본 {@code packet}은 건드리지 않고 {@code stat_exclusion}에 규칙만 둔다. 규칙을 넣거나 지우면 그 규칙이 걸리는
 * {@code (mac, sensor_type, 시)} 버킷을 {@code stat_recompute} 대기열에 넣고(같은 트랜잭션), 커밋 뒤
 * {@link StatsJob#requestRecomputeAsync()}로 그 버킷만 다시 계산한다(진동은 활성 통계 기준). 다른 프로세스가
 * 통계 작업을 맡는 구성이어도 대기열은 다음 통계 주기에 처리된다.
 */
public interface StatExclusionService {


    public static final Set<String> SCOPES = Set.of("range", "packet", "set");

    public static final Set<String> REASONS = Set.of("anomaly", "maintenance", "relocated", "other");


    /** 규칙 목록(권한 범위)과 처리 대기 중인 부분 재집계 버킷 수. */
    ItemsResponse<StatExclusionVO> list(AppUserPrincipal user, String mac);


    /** 패킷 1건을 통계에서 빼고 있는 규칙들(분석 화면 토글 상태). */
    List<StatExclusionVO> rulesForPacket(AppUserPrincipal user, long packetId);


    /**
     * 규칙 등록(운영자 이상).
     * <ul>
     *   <li>{@code range}: {@code mac}, {@code startAt}·{@code endAt} 중 하나 이상(구간 [start, end), 비우면 처음부터/이후 계속)</li>
     *   <li>{@code packet}: {@code packetId}(MAC은 패킷에서)</li>
     *   <li>{@code set}: {@code mac}, {@code setKey}(ADXL X·Y·Z 세트)</li>
     * </ul>
     */
    OkResponse create(AppUserPrincipal user, StatExclusionRequest body, String ip);


    /** 규칙 삭제(복원). 규칙이 걸려 있던 버킷을 다시 계산해 원래 통계로 되돌린다. */
    OkResponse delete(AppUserPrincipal user, long id, String ip);
}
