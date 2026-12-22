package com.sensorplatform.user.vo;

import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 역할별 허용 페이지(app_role_page) 행 */
@Getter
@Setter
@NoArgsConstructor
public class RolePageVO {

    /** 역할 코드 */
    private String roleCode;

    /** 화면·하위 탭 권한 키 */
    private String pageKey;
}
