package com.sensorplatform.user.vo;

import com.fasterxml.jackson.annotation.JsonIgnore;
import java.util.Date;
import java.util.List;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 사용자(app_user) 행. 관리자 사용자 목록 응답 및 등록·잠금 조회 파라미터 */
@Getter
@Setter
@NoArgsConstructor
public class UserVO {

    /** 사용자 ID */
    private Long id;

    /** 로그인 아이디 */
    private String username;

    /** BCrypt 비밀번호 해시(응답 제외) */
    @JsonIgnore
    private String passwordHash;

    /** 표시 이름 */
    private String displayName;

    /** 역할 코드 */
    private String role;

    /** 계정 활성 여부 */
    private Boolean enabled;

    /** 연속 로그인 실패 횟수 */
    private Integer failedLoginCount;

    /** 잠금 해제 시각 */
    private Date lockedUntil;

    /** 마지막 로그인 시각 */
    private Date lastLoginAt;

    /** 생성 시각 */
    private Date createdAt;

    /** 배정 센서 그룹(목록 조합) */
    private List<SensorGroupVO> groups;

    /** 현재 잠금 상태(목록 조합) */
    private Boolean locked;
}
