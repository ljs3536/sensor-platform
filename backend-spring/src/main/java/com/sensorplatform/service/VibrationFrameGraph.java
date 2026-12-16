package com.sensorplatform.service;

import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.stereotype.Service;

/**
 * 실시간 모니터 진동 프레임 그래프 계산 창구(모니터 REST·WebSocket 공용).
 * <p>
 * Phase D부터 {@link DspService#frame(Map)}을 통해 Java DSP 엔진(또는 {@code DSP_ENGINE=shadow|compute})으로 계산한다.
 */
@Service
public class VibrationFrameGraph {

    private final DspService dsp;

    public VibrationFrameGraph(DspService dsp) {
        this.dsp = dsp;
    }

    /** 진동 축 프레임 목록을 보기 옵션대로 그래프(시간 파형·스펙트럼 등)로 변환한다. */
    public Map<String, Object> curves(String mac, String sensorType, Object frames, Map<String, Object> options) {
        return compute(mac, sensorType, frames, "curves", options);
    }

    /** 진동 축 프레임 목록의 FFT→IFFT 왕복 검증 결과를 계산한다. */
    public Map<String, Object> ifft(String mac, String sensorType, Object frames, Object options) {
        return compute(mac, sensorType, frames, "ifft", options);
    }

    private Map<String, Object> compute(String mac, String sensorType, Object frames, String mode, Object options) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("device", mac);
        body.put("sensorType", sensorType);
        body.put("frames", frames);
        body.put("mode", mode);
        if (options != null) {
            body.put("options", options);
        }
        return dsp.frame(body);
    }
}
