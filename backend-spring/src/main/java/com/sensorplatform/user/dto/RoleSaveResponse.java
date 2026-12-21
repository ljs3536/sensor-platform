package com.sensorplatform.user.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 역할 등록·수정 결과(등록은 ok 없음) */
@JsonInclude(JsonInclude.Include.NON_NULL)
@Getter
@Setter
@NoArgsConstructor
public class RoleSaveResponse {

    /** 처리 성공(수정 응답만) */
    private Boolean ok;

    /** 역할 코드 */
    private String code;

    /** 표시 이름 */
    private String name;

    /** 설명 */
    private String description;

    /** 조작 권한 */
    private Boolean canOperate;

    /** 허용 페이지 키 */
    private List<String> allowedPages;
}
