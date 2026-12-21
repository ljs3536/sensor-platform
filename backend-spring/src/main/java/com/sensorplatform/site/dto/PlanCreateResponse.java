package com.sensorplatform.site.dto;

import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 평면도 등록 결과 */
@Getter
@Setter
@NoArgsConstructor
public class PlanCreateResponse {

    /** 평면도 ID */
    private Long id;

    /** 이름 */
    private String name;

    /** 저장 파일명 */
    private String file;

    /** 가로 픽셀 */
    private Integer width;

    /** 세로 픽셀 */
    private Integer height;

    /** 표시 순서 */
    private Integer sortOrder;
}
