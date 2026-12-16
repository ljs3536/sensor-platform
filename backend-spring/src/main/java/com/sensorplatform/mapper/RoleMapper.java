package com.sensorplatform.mapper;

import java.util.List;
import java.util.Map;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/**
 * 동적 역할({@code app_role}) CRUD 및 역할별 사용자 배정 수 조회를 위한 MyBatis 매퍼.
 * <p>
 * SQL 정의는 {@code mapper/RoleMapper.xml}에 위치한다.
 */
@Mapper
public interface RoleMapper {

    /** 전체 역할 목록과 각 역할에 배정된 사용자 수({@code userCount})를 조회한다. */
    List<Map<String, Object>> selectAllRoles();

    /** 역할 코드로 단건 역할 정보를 조회한다. */
    Map<String, Object> findRoleByCode(@Param("code") String code);

    /** 지정된 역할 코드의 존재 여부(건수)를 확인한다. */
    int countRoleByCode(@Param("code") String code);

    /** 해당 역할에 배정된 사용자 수를 조회한다(삭제 가능 여부 확인용). */
    int countUsersByRole(@Param("code") String code);

    /** 사용자 정의 역할을 신규 등록한다({@code is_system=0, is_admin=0}). */
    int insertRole(
            @Param("code") String code,
            @Param("name") String name,
            @Param("description") String description,
            @Param("canOperate") boolean canOperate,
            @Param("allowedPages") String allowedPages);

    /** 역할의 이름·설명·조작 권한·허용 페이지 JSON을 갱신한다. */
    int updateRole(
            @Param("code") String code,
            @Param("name") String name,
            @Param("description") String description,
            @Param("canOperate") boolean canOperate,
            @Param("allowedPages") String allowedPages);

    /** 기본 시스템 역할이 아닌 사용자 정의 역할을 삭제한다. */
    int deleteRole(@Param("code") String code);
}
