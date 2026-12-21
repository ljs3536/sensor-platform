package com.sensorplatform.auth.dto;

import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 로그인 요청 */
@Getter
@Setter
@NoArgsConstructor
public class LoginRequest {

    /** 아이디 */
    private String username;

    /** 비밀번호 */
    private String password;
}
