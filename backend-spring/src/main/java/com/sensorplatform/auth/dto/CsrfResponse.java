package com.sensorplatform.auth.dto;

import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** CSRF 토큰 응답 */
@Getter
@Setter
@NoArgsConstructor
public class CsrfResponse {

    /** 토큰 값 */
    private String token;

    /** 요청 헤더 이름 */
    private String headerName;
}
