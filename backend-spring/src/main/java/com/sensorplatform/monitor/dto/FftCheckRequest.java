package com.sensorplatform.monitor.dto;

import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** FFT→IFFT 복원 검증 요청 */
@Getter
@Setter
@NoArgsConstructor
public class FftCheckRequest {

    /** 센서 MAC(생략 시 최근 수신 장비) */
    private String device;

    /** 검증할 프레임(생략 시 최신 수신 프레임) */
    private Object frames;

    /** 센서 종류 */
    private String sensorType = "ADXL";

    /** 보기 옵션 */
    private Object options;
}
