package com.sensorplatform.mapper;

import java.util.List;
import java.util.Map;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/**
 * 시스템 공통 인프라 테이블(DB 헬스 핑, {@code app_setting}, {@code audit_log}, {@code SPRING_SESSION}) MyBatis 매퍼.
 * <p>
 * SQL 정의는 {@code mapper/SystemMapper.xml}에 위치한다.
 */
@Mapper
public interface SystemMapper {

    /** MariaDB 연결 상태 점검용 경량 핑({@code SELECT 1})을 실행한다. */
    Integer ping();

    /** {@code app_setting} 테이블에서 지정된 키의 JSON 설정 문자열을 조회한다. */
    String findSettingValue(@Param("key") String key);

    /** {@code app_setting} 테이블에 키-값 설정을 INSERT 또는 ON DUPLICATE KEY UPDATE한다. */
    int upsertSetting(@Param("key") String key, @Param("value") String value);

    /** {@code audit_log} 테이블에 감사 이벤트 1건을 기록한다. */
    int insertAuditLog(
            @Param("userId") Long userId,
            @Param("username") String username,
            @Param("action") String action,
            @Param("targetMac") String targetMac,
            @Param("detail") String detail,
            @Param("ipAddr") String ipAddr);

    /** 필터 조건에 해당하는 감사 로그 총 건수를 조회한다. */
    long countAuditLogs(
            @Param("userId") Long userId,
            @Param("mac") String mac,
            @Param("action") String action,
            @Param("start") String start,
            @Param("end") String end);

    /** 필터 조건에 해당하는 감사 로그 목록을 최신순으로 페이징 조회한다. */
    List<Map<String, Object>> selectAuditLogs(
            @Param("userId") Long userId,
            @Param("mac") String mac,
            @Param("action") String action,
            @Param("start") String start,
            @Param("end") String end,
            @Param("limit") int limit,
            @Param("offset") int offset);

    /** 특정 사용자의 모든 Spring Session 행을 강제 삭제한다. */
    int deleteSessionsByUsername(@Param("username") String username);

    /** 현재 유지할 세션 ID를 제외한 특정 사용자의 나머지 세션을 모두 삭제한다. */
    int deleteOtherSessionsByUsername(
            @Param("username") String username,
            @Param("keepSessionId") String keepSessionId);
}
