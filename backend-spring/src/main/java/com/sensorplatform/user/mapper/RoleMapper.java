package com.sensorplatform.user.mapper;

import com.sensorplatform.user.vo.RolePageVO;
import com.sensorplatform.user.vo.RoleVO;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/**
 * 동적 역할({@code app_role})·허용 페이지({@code app_role_page}) CRUD 및 역할별 사용자 배정 수 조회를 위한 MyBatis 매퍼.
 * <p>
 * SQL 정의는 {@code mapper/user/RoleMapper.xml}에 위치한다.
 */
@Mapper
public interface RoleMapper {

    /** 전체 역할 목록과 각 역할에 배정된 사용자 수({@code userCount})를 조회한다. */
    List<RoleVO> selectAllRoles();

    /** 역할 코드로 단건 역할 정보를 조회한다. */
    RoleVO findRoleByCode(@Param("code") String code);

    /** 전체 역할의 허용 페이지 행({@code app_role_page})을 조회한다. */
    List<RolePageVO> selectAllRolePages();

    /** 역할 하나의 허용 페이지 키 목록을 조회한다. */
    List<String> selectPagesByRole(@Param("code") String code);

    /** 역할의 허용 페이지를 모두 지운다(교체 전 단계). */
    int deleteRolePages(@Param("code") String code);

    /** 역할의 허용 페이지를 일괄 등록한다(빈 목록이면 호출하지 않는다). */
    int insertRolePages(@Param("code") String code, @Param("pages") List<String> pages);

    /** 지정된 역할 코드의 존재 여부(건수)를 확인한다. */
    int countRoleByCode(@Param("code") String code);

    /** 해당 역할에 배정된 사용자 수를 조회한다(삭제 가능 여부 확인용). */
    int countUsersByRole(@Param("code") String code);

    /** 사용자 정의 역할을 신규 등록한다({@code is_system=0, is_admin=0}). */
    int insertRole(RoleVO role);

    /** 역할의 이름·설명·조작 권한을 갱신한다(허용 페이지는 {@link #deleteRolePages}·{@link #insertRolePages}). */
    int updateRole(RoleVO role);

    /** 기본 시스템 역할이 아닌 사용자 정의 역할을 삭제한다. */
    int deleteRole(@Param("code") String code);
}
