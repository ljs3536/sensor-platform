package com.sensorplatform.site.dto;

import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 평면도 이름·표시 순서 수정 요청 */
@Getter
@Setter
@NoArgsConstructor
public class PlanPatchRequest {

    /** 이름(NULL = 그대로) */
    private String name;

    /** 표시 순서(NULL = 그대로) */
    private Integer sortOrder;

    /** 관리 그룹(NULL = 그대로, 0 = 전사 평면도로. 전사 평면도는 ADMIN만 지정) */
    private Long groupId;
}
