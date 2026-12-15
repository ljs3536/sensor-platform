package com.sensorplatform.mapper;

import java.util.List;
import java.util.Map;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

@Mapper
public interface RoleMapper {

    List<Map<String, Object>> selectAllRoles();

    Map<String, Object> findRoleByCode(@Param("code") String code);

    int countRoleByCode(@Param("code") String code);

    int countUsersByRole(@Param("code") String code);

    int insertRole(
            @Param("code") String code,
            @Param("name") String name,
            @Param("description") String description,
            @Param("canOperate") boolean canOperate,
            @Param("allowedPages") String allowedPages);

    int updateRole(
            @Param("code") String code,
            @Param("name") String name,
            @Param("description") String description,
            @Param("canOperate") boolean canOperate,
            @Param("allowedPages") String allowedPages);

    int deleteRole(@Param("code") String code);
}
