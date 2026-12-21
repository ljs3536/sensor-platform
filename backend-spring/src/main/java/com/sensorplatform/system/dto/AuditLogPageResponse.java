package com.sensorplatform.system.dto;

import com.sensorplatform.system.vo.AuditLogVO;
import java.util.List;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 감사 로그 페이지(0부터 시작하는 page) */
@Getter
@Setter
@NoArgsConstructor
public class AuditLogPageResponse {

    /** 로그 행 */
    private List<AuditLogVO> items;

    /** 전체 건수 */
    private Long total;

    /** 페이지(0부터) */
    private Integer page;

    /** 페이지 크기 */
    private Integer size;
}
