package com.sensorplatform.user.dto;

import com.sensorplatform.common.dto.PatchRequest;
import java.util.List;
import lombok.Getter;

/** 역할 등록·수정 요청(수정은 보낸 항목만 바꾼다) */
@Getter
public class RoleSaveRequest extends PatchRequest {

    /** 역할 코드(등록 전용) */
    private String code;

    /** 표시 이름 */
    private String name;

    /** 설명 */
    private String description;

    /** 조작 권한 */
    private Boolean canOperate;

    /** 허용 페이지 키 */
    private List<String> allowedPages;

    public void setCode(String code) {
        this.code = code;
        mark("code");
    }

    public void setName(String name) {
        this.name = name;
        mark("name");
    }

    public void setDescription(String description) {
        this.description = description;
        mark("description");
    }

    public void setCanOperate(Boolean canOperate) {
        this.canOperate = canOperate;
        mark("canOperate");
    }

    public void setAllowedPages(List<String> allowedPages) {
        this.allowedPages = allowedPages;
        mark("allowedPages");
    }
}
