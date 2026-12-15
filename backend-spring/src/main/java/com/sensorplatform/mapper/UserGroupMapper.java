package com.sensorplatform.mapper;

import java.sql.Timestamp;
import java.util.List;
import java.util.Map;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

@Mapper
public interface UserGroupMapper {

    int countUsers();

    int insertUser(Map<String, Object> param);

    Map<String, Object> findUserByUsername(@Param("username") String username);

    int updateLoginLock(
            @Param("id") long id,
            @Param("failedCount") int failedCount,
            @Param("lockedUntil") Timestamp lockedUntil);

    int updateLoginFailed(@Param("id") long id, @Param("failedCount") int failedCount);

    int updateLoginSuccess(@Param("id") long id);

    String findPasswordHashById(@Param("id") long id);

    int updatePasswordHash(@Param("id") long id, @Param("passwordHash") String passwordHash);

    List<Map<String, Object>> selectUserGroups(@Param("userId") long userId);

    List<Map<String, Object>> selectAllUsers();

    List<Map<String, Object>> selectAllUserGroupLinks();

    Map<String, Object> findUserForUpdate(@Param("id") long id);

    int countOtherActiveAdmins(@Param("id") long id);

    int updateUserDisplayName(@Param("id") long id, @Param("displayName") String displayName);

    int updateUserRole(@Param("id") long id, @Param("role") String role);

    int updateUserEnabled(@Param("id") long id, @Param("enabled") boolean enabled);

    int unlockUser(@Param("id") long id);

    int resetUserPassword(@Param("id") long id, @Param("passwordHash") String passwordHash);

    String findUsernameById(@Param("id") long id);

    int deleteUserGroups(@Param("userId") long userId);

    int insertUserGroup(@Param("userId") long userId, @Param("groupId") long groupId);

    List<Map<String, Object>> selectAllGroups();

    int countGroupById(@Param("id") long id);

    int insertGroup(Map<String, Object> param);

    int updateGroupName(@Param("id") long id, @Param("name") String name);

    int updateGroupDescription(@Param("id") long id, @Param("description") String description);

    int updateGroupParent(@Param("id") long id, @Param("parentId") Long parentId);

    int deleteGroup(@Param("id") long id);

    Long findGroupParentId(@Param("id") long id);

    List<String> selectGroupAssignedMacs(@Param("groupId") long groupId);

    List<String> selectUnassignedMacs();

    int deleteGroupDevices(@Param("groupId") long groupId);

    int insertGroupDevice(@Param("groupId") long groupId, @Param("mac") String mac);

    List<String> selectAllowedMacsByUserId(@Param("userId") long userId);
}
