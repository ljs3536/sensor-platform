package com.sensorplatform.mapper;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/**
 * 통계 제외 규칙({@code stat_exclusion})과 부분 재집계 대기열({@code stat_recompute}) MyBatis 매퍼(Phase F).
 * SQL은 {@code mapper/StatExclusionMapper.xml}.
 */
@Mapper
public interface StatExclusionMapper {

    /** 규칙 목록(최신순). {@code mac}이 있으면 그 장치만, 없으면 권한 범위 전체. */
    List<Map<String, Object>> selectExclusions(@Param("mac") String mac, @Param("isAdmin") boolean isAdmin,
                                               @Param("allowedMacs") Collection<String> allowedMacs, @Param("limit") int limit);

    Map<String, Object> findExclusion(@Param("id") long id);

    /** 같은 대상(단건·세트) 규칙이 이미 있는지. */
    Long findSameTarget(@Param("mac") String mac, @Param("scope") String scope, @Param("packetId") Long packetId,
                        @Param("setKey") String setKey);

    int insertExclusion(Map<String, Object> param);

    int deleteExclusion(@Param("id") long id);

    /** 규칙 1건이 걸리는 (mac, sensor_type, 시) 버킷을 재집계 대기열에 넣는다. 반환: 영향 버킷 수(신규+갱신). */
    int enqueueForRule(Map<String, Object> rule);

    /** 패킷 1건을 제외하는 규칙들(단건·세트·구간). 분석 화면 '통계에서 제외' 토글 상태용. */
    List<Map<String, Object>> selectRulesForPacket(@Param("packetId") long packetId);

    /** 장치별 규칙 수. */
    List<Map<String, Object>> countByMac(@Param("macs") Collection<String> macs);

    /** 규칙 대상 패킷 수(통계에서 빠지는 원본 패킷 수 미리 보기). */
    long countTargetPackets(Map<String, Object> rule);
}
