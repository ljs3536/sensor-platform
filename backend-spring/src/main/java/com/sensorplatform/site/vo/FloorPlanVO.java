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

    /** 관리 그룹 ID(NULL = 전사 평면도, ADMIN만 편집) */
    private Long groupId;

    /** 요청자가 이름·이미지·삭제·관리 그룹을 바꿀 수 있는지(평면도 배치 화면 목록에서만 채움) */
    private Boolean editable;

    /** 등록 시각 */
    private Date createdAt;
}
