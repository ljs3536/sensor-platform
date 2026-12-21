package com.sensorplatform.model.vo;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.Date;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 진행 중인 학습(상태 화면 · 중복 학습 확인 · 상태 동기화) */
@Getter
@Setter
@NoArgsConstructor
public class TrainingJobVO {

    /** 모델 ID */
    private Long id;

    /** 모델 이름 */
    private String name;

    /** MAC */
    private String mac;

    /** 학습 표본 수 */
    private Integer sampleCount;

    /** 시작 시각 */
    private Date createdAt;

    /** 경과 초(AI 서버가 실행 중일 때만) */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Object elapsedSeconds;

    /** AI 서버에서 실행 중인지(확인 불가면 NULL) */
    private Boolean running;

    /** 모델 파일 키(동기화용) */
    @JsonIgnore
    private String fileKey;

    /** 생성 후 경과 초(동기화용) */
    @JsonIgnore
    private Long ageS;
}
