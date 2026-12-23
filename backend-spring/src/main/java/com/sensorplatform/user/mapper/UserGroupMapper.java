package com.sensorplatform.user.mapper;

import com.sensorplatform.user.vo.SensorGroupVO;
import com.sensorplatform.user.vo.UserVO;
import java.sql.Timestamp;
import java.util.Collection;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/**
 * 사용자({@code app_user}), 계층형 센서 그룹({@code sensor_group}), 사용자-그룹 및 그룹-장치 매핑 MyBatis 매퍼.
 *
 * SQL 정의는 {@code mapper/user/UserGroupMapper.xml}에 위치한다.
 */
@Mapper
public interface UserGroupMapper {

    /** 전체 사용자 수를 조회한다(초기 관리자 시딩 여부 확인용). */
    int countUsers();

    /** 신규 사용자를 등록한다(생성 키는 {@code param.id}에 주입). */
    int insertUser(UserVO user);

    /** 로그인 아이디로 사용자 인증·잠금 정보를 조회한다. */
    UserVO findUserByUsername(@Param("username") String username);

    /** 연속 로그인 실패로 계정을 잠금 처리하고 실패 횟수와 잠금 해제 시각을 갱신한다. */
    int updateLoginLock(
            @Param("id") long id,
            @Param("failedCount") int failedCount,
            @Param("lockedUntil") Timestamp lockedUntil);

    /** 로그인 실패 횟수를 누적 갱신한다(잠금 임계치 미만). */
    int updateLoginFailed(@Param("id") long id, @Param("failedCount") int failedCount);

    /** 로그인 성공 시 실패 횟수·잠금 시각을 초기화하고 최종 로그인 시각을 기록한다. */
    int updateLoginSuccess(@Param("id") long id);

    /** 비밀번호 검증을 위해 사용자 ID의 BCrypt 해시를 조회한다. */
    String findPasswordHashById(@Param("id") long id);

    /** 사용자의 비밀번호 해시를 갱신한다. */
    int updatePasswordHash(@Param("id") long id, @Param("passwordHash") String passwordHash);

    /** 특정 사용자에게 배정된 센서 그룹 목록을 조회한다. */
    List<SensorGroupVO> selectUserGroups(@Param("userId") long userId);

    /** 관리자용 전체 사용자 목록을 조회한다(비밀번호 해시 제외). */
    List<UserVO> selectAllUsers();

    /** 전체 사용자-그룹 연결 정보를 일괄 조회한다(목록 조합용). */
    List<SensorGroupVO> selectAllUserGroupLinks();

    /** 사용자 수정 전 동시성 보호를 위해 {@code app_user} 행을 {@code FOR UPDATE}로 잠그고 조회한다. */
    UserVO findUserForUpdate(@Param("id") long id);

    /** 지정 사용자를 제외한 활성 관리자 수를 조회한다(마지막 관리자 강등/비활성화 방지). */
    int countOtherActiveAdmins(@Param("id") long id);

    /** 사용자의 표시 이름을 변경한다. */
    int updateUserDisplayName(@Param("id") long id, @Param("displayName") String displayName);

    /** 사용자의 역할 코드를 변경한다. */
    int updateUserRole(@Param("id") long id, @Param("role") String role);

    /** 사용자의 계정 활성화 상태를 변경한다. */
    int updateUserEnabled(@Param("id") long id, @Param("enabled") boolean enabled);

    /** 잠긴 계정의 실패 횟수와 잠금 시각을 초기화하여 잠금을 해제한다. */
    int unlockUser(@Param("id") long id);

    /** 관리자에 의한 비밀번호 초기화 시 새 해시를 저장하고 잠금을 함께 해제한다. */
    int resetUserPassword(@Param("id") long id, @Param("passwordHash") String passwordHash);

    /** 사용자 ID로 로그인 아이디({@code username})를 조회한다. */
    String findUsernameById(@Param("id") long id);

    /** 사용자의 기존 센서 그룹 배정을 모두 삭제한다. */
    int deleteUserGroups(@Param("userId") long userId);

    /** 사용자-센서 그룹 배정 1건을 추가한다. */
    int insertUserGroup(@Param("userId") long userId, @Param("groupId") long groupId);

    /** 전체 센서 그룹 목록(그룹별 장치 수·사용자 수 포함)을 조회한다. */
    List<SensorGroupVO> selectAllGroups();

    /** 센서 그룹 ID 존재 건수를 조회한다. */
    int countGroupById(@Param("id") long id);

    /** 신규 센서 그룹을 등록한다(생성 키는 {@code param.id}에 주입). */
    int insertGroup(SensorGroupVO group);

    /** 센서 그룹 이름을 변경한다. */
    int updateGroupName(@Param("id") long id, @Param("name") String name);

    /** 센서 그룹 설명을 변경한다. */
    int updateGroupDescription(@Param("id") long id, @Param("description") String description);

    /** 센서 그룹의 상위 그룹({@code parent_id})을 변경한다. */
    int updateGroupParent(@Param("id") long id, @Param("parentId") Long parentId);

    /** 센서 그룹을 삭제한다. */
    int deleteGroup(@Param("id") long id);

    /** 순환 참조 검사를 위해 특정 그룹의 상위 그룹 ID를 조회한다. */
    Long findGroupParentId(@Param("id") long id);

    /** 특정 그룹에 직접 배정된 MAC 주소 목록을 조회한다. */
    List<String> selectGroupAssignedMacs(@Param("groupId") long groupId);

    /** 어느 그룹에도 속하지 않은 미배정 장치 MAC 목록을 조회한다. */
    List<String> selectUnassignedMacs();

    /** 특정 그룹의 기존 장치 매핑을 모두 삭제한다. */
    int deleteGroupDevices(@Param("groupId") long groupId);

    /** 그룹-장치 매핑 1건을 추가한다. */
    int insertGroupDevice(@Param("groupId") long groupId, @Param("mac") String mac);

    /** 재귀 CTE로 사용자에게 배정된 그룹 및 모든 하위 그룹의 허용 MAC 목록을 조회한다. */
    List<String> selectAllowedMacsByUserId(@Param("userId") long userId);

    /** 사용자의 소속 그룹과 그 모든 하위 그룹 ID(재귀 CTE). 관리자 메뉴 범위 계산용. */
    List<Long> selectGroupSubtreeIds(@Param("userId") long userId);

    /** 주어진 MAC 중 어느 그룹에든 배정된 MAC. */
    List<String> selectGroupedMacs(@Param("macs") Collection<String> macs);

    /** 그룹과 모든 하위 그룹에 배정된 MAC(재귀 CTE) */
    List<String> selectSubtreeMacs(@Param("groupId") long groupId);

    /** 주어진 그룹들에서 주어진 MAC의 배정을 지운다(하위 그룹으로 옮길 때 조상 그룹의 직접 배정 정리). */
    int deleteGroupDevicesIn(@Param("groupIds") Collection<Long> groupIds, @Param("macs") Collection<String> macs);

    /** 바로 아래 하위 그룹 수 */
    int countChildGroups(@Param("id") long id);
}
