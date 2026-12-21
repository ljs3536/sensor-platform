package com.sensorplatform.model.vo;

/** 전처리 스냅샷({@code preprocessConfig})까지 응답에 내보내는 진단모델(기본 모델 상태·상세용). */
public class AiModelConfigVO extends AiModelVO {

    /** 전처리 스냅샷 */
    public Object getPreprocessConfig() {
        return getPreprocessSnapshot();
    }
}
