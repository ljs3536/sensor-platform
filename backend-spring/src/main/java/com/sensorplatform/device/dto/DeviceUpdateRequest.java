package com.sensorplatform.device.dto;

import java.util.Map;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 장치 속성 수정 요청. API마다 자기 항목만 읽는다(기본 정보 / visible / kind-view) */
@Getter
@Setter
@NoArgsConstructor
public class DeviceUpdateRequest {

    /** 표시 이름 */
    private String displayName;

    /** 설치 위치 */
    private String location;

    /** 확장 메타(자유 형식) */
    private Map<String, Object> meta;

    /** 현황·통계 표시 여부 */
    private Boolean visible;

    /** 종류별 표시 설정(자유 형식) */
    private Map<String, Object> kindView;

    /** 등록 시 넣을 센서 그룹(어느 그룹에도 없는 센서를 등록할 때. ADMIN은 선택) */
    private Long groupId;
}
