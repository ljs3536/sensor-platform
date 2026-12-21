package com.sensorplatform.model.vo;

import java.util.List;
import java.util.Map;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 진단모델 상세(점수 분포·적용 장치·추론 통계) */
@Getter
@Setter
@NoArgsConstructor
public class ModelDetailVO extends AiModelConfigVO {

    /** 학습 정상 점수 분포 */
    private Object trainScores;

    /** 학습 패킷 수 */
    private Long packetCount;

    /** 적용 중인 장치 */
    private List<AppliedDeviceVO> appliedDevices;

    /** 전처리 요약 */
    private Map<String, Object> preprocess;

    /** 자동 추론 통계 */
    private ModelInferStatsVO inferStats;
}
