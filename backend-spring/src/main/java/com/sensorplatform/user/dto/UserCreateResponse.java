package com.sensorplatform.user.dto;

import java.util.List;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 사용자 등록 결과 */
@Getter
@Setter
@NoArgsConstructor
public class UserCreateResponse {

    /** 사용자 ID */
    private Long id;

    /** 아이디 */
    private String username;

    /** 표시 이름 */
    private String displayName;

    /** 역할 코드 */
    private String role;

    /** 배정 그룹 ID */
    private List<Long> groupIds;
}
