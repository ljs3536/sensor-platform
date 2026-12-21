package com.sensorplatform.site.vo;

import java.util.Date;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 평면도(floor_plan) 행 */
@Getter
@Setter
@NoArgsConstructor
public class FloorPlanVO {

    /** 평면도 ID */
    private Long id;

    /** 이름 */
    private String name;

    /** 저장 이미지 파일명 */
    private String file;

    /** 원본 가로 픽셀 */
    private Integer width;

    /** 원본 세로 픽셀 */
    private Integer height;

    /** 표시 순서 */
    private Integer sortOrder;

    /** 등록 시각 */
    private Date createdAt;
}
