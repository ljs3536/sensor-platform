package com.sensorplatform.model.dto;

import com.sensorplatform.model.service.VibModelService.VibSettings;
import com.sensorplatform.model.vo.AiModelConfigVO;
import com.sensorplatform.model.vo.TrainingJobVO;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** AI 서버·전역 자동 추론·기본 모델·진행 중 학습 상태 */
@Getter
@Setter
@NoArgsConstructor
public class ModelStatusResponse {

    /** AI 서버 상태 */
    private AiServerStatus aiServer;

    /** 전역 초음파 자동 추론 여부 */
    private Boolean autoInferEnabled;

    /** 진동 자동 추론 설정 */
    private VibSettings vibAutoInfer;

    /** 기본 모델 */
    private AiModelConfigVO defaultModel;

    /** 진행 중 학습(없으면 NULL) */
    private TrainingJobVO job;

    /** 학습 표본 수 제한 */
    private TrainLimits limits;

    /** AI 서버 상태 */
    @Getter
    @Setter
    @NoArgsConstructor
    public static class AiServerStatus {

        /** 정상 여부 */
        private Boolean ok;

        /** 연결 가능 여부 */
        private Boolean reachable;

        /** 서버 역할 */
        private Object role;

        /** 추론 작업자 현황 */
        private Object inferWorkers;

        /** 학습 작업자 현황 */
        private Object trainWorkers;
    }

    /** 학습 표본 수 제한 */
    @Getter
    @Setter
    @NoArgsConstructor
    public static class TrainLimits {

        /** 최소 */
        private Integer minTrainPackets;

        /** 최대 */
        private Integer maxTrainPackets;
    }
}
