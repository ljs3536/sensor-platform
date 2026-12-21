package com.sensorplatform.user.dto;

import com.sensorplatform.common.dto.PatchRequest;
import lombok.Getter;

/** 센서 그룹 등록·수정 요청(수정은 보낸 항목만 바꾼다) */
@Getter
public class GroupSaveRequest extends PatchRequest {

    /** 그룹 이름 */
    private String name;

    /** 설명 */
    private String description;

    /** 상위 그룹 ID(NULL = 최상위) */
    private Long parentId;

    public void setName(String name) {
        this.name = name;
        mark("name");
    }

    public void setDescription(String description) {
        this.description = description;
        mark("description");
    }

    public void setParentId(Long parentId) {
        this.parentId = parentId;
        mark("parentId");
    }
}
