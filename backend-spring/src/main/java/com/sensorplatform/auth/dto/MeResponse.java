package com.sensorplatform.auth.dto;

import com.sensorplatform.user.vo.SensorGroupVO;
import java.util.List;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 로그인 사용자 정보(역할·허용 페이지·소속 그룹) */
@Getter
@Setter
@NoArgsConstructor
public class MeResponse {

    /** 사용자 ID */
    private Long id;

    /** 아이디 */
    private String username;

    /** 표시 이름 */
    private String displayName;

    /** 역할 코드 */
    private String role;

    /** 역할 이름 */
    private String roleName;

    /** 관리자 여부 */
    private Boolean isAdmin;

    /** 조작 권한 여부 */
    private Boolean canOperate;

    /** 허용 페이지 키 */
    private List<String> allowedPages;

    /** 소속 그룹 */
    private List<SensorGroupVO> groups;

    /** 전체 장치 접근 여부 */
    private Boolean allMacs;
}
