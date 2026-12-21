package com.sensorplatform.model.dto;

import com.sensorplatform.model.vo.VibSampleInferVO;
import java.util.List;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 진동 표본 1건의 추론 이력 */
@Getter
@Setter
@NoArgsConstructor
public class VibSampleHistoryResponse {

    /** MAC */
    private String mac;

    /** 이력 */
    private List<VibSampleInferVO> rows;
}
