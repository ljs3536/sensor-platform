package com.sensorplatform.model.dto;

import com.sensorplatform.common.dto.BaseResponse;
import java.util.List;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 일괄 선택용 표본 목록([ID 또는 세트 키, 수신 시각]) */
@Getter
@Setter
@NoArgsConstructor
public class SampleIdListResponse extends BaseResponse {

    /** 전체 건수 */
    private Long total;

    /** 최대 건수 */
    private Integer limit;

    /** [키, 수신 시각] 목록 */
    private List<List<Object>> ids;
}
