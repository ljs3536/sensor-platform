package com.sensorplatform.user.vo;

import com.fasterxml.jackson.annotation.JsonIgnore;
import java.util.Date;
import java.util.List;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 역할(app_role) 행 */
@Getter
@Setter
@NoArgsConstructor
public class RoleVO {

    /** 역할 코드 */
    private String code;

    /** 표시 이름 */
    private String name;

    /** 설명 */
    private String description;

    /** 기본 시스템 역할 여부 */
    private Boolean isSystem;

    /** 관리자 역할 여부 */
    private Boolean isAdmin;

    /** 조작 권한 여부 */
    private Boolean canOperate;

    /** 허용 페이지 JSON 원문(DB) */
    @JsonIgnore
    private String allowedPagesJson;

    /** 허용 페이지 키 목록 */
    private List<String> allowedPages;

    /** 생성 시각 */
    private Date createdAt;

    /** 수정 시각 */
    private Date updatedAt;

    /** 배정 사용자 수 */
    private Long userCount;
}
