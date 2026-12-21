package com.sensorplatform.analysis.service;

import java.util.Map;

/**
 * 실시간 모니터 진동 프레임 그래프 계산 창구(모니터 REST·WebSocket 공용).
 * <p>
 * Phase D부터 {@link DspService#frame(Map)}을 통해 Java DSP 엔진으로 계산한다.
 */
public interface VibrationFrameGraph {


    /** 진동 축 프레임 목록을 보기 옵션대로 그래프(시간 파형·스펙트럼 등)로 변환한다. */
    Map<String, Object> curves(String mac, String sensorType, Object frames, Map<String, Object> options);


    /** 진동 축 프레임 목록의 FFT→IFFT 왕복 검증 결과를 계산한다. */
    Map<String, Object> ifft(String mac, String sensorType, Object frames, Object options);
}
