package com.sensorplatform.auth.dto;

import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 비밀번호 변경(본인: 현재 비밀번호 필요)·초기화(관리자: 새 비밀번호만) 요청 */
@Getter
@Setter
@NoArgsConstructor
public class PasswordRequest {

    /** 현재 비밀번호(본인 변경 시) */
    private String currentPassword;

    /** 새 비밀번호 */
    private String newPassword;
}
