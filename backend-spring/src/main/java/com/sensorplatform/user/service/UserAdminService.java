package com.sensorplatform.user.service;

import com.sensorplatform.common.security.AppUserPrincipal;
import com.sensorplatform.user.dto.UserCreateResponse;
import com.sensorplatform.user.dto.UserSaveRequest;
import com.sensorplatform.user.vo.UserVO;
import java.util.List;

/**
 * 관리자용 사용자 관리(목록·등록·수정·비밀번호 초기화).
 * 역할·활성 상태가 바뀌거나 비밀번호를 초기화하면 그 사용자의 기존 세션을 즉시 끝낸다.
 */
public interface UserAdminService {

    /** 전체 사용자(배정 그룹, 현재 잠금 여부 포함). 비밀번호 해시는 응답에서 빠진다. */
    List<UserVO> listUsers();

    /** 사용자를 등록하고 초기 그룹을 배정한다. */
    UserCreateResponse createUser(UserSaveRequest req);

    /**
     * 사용자 정보를 수정한다(본문에 있는 항목만). 마지막 활성 관리자의 강등·비활성화는 409로 막는다.
     * 변경 내역은 감사 로그(USER_UPDATE)로 남긴다.
     *
     * @param admin 작업한 관리자
     * @param ip    클라이언트 IP(감사 로그용)
     * @return 기존 세션을 끝냈는지
     */
    boolean updateUser(AppUserPrincipal admin, long id, UserSaveRequest req, String ip);

    /** 비밀번호를 초기화하고 잠금을 풀며 기존 세션을 모두 끝낸다. */
    void resetPassword(long id, String newPassword);
}
