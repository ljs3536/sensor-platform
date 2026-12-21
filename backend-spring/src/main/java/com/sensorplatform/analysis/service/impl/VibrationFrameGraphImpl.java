package com.sensorplatform.analysis.service.impl;

import com.sensorplatform.analysis.service.DspService;
import com.sensorplatform.analysis.service.VibrationFrameGraph;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.stereotype.Service;

/** {@link VibrationFrameGraph} 구현. */
@Service("vibrationFrameGraph")
public class VibrationFrameGraphImpl implements VibrationFrameGraph {

    private final DspService dsp;

    public VibrationFrameGraphImpl(DspService dsp) {
        this.dsp = dsp;
    }

    /** 진동 축 프레임 목록을 보기 옵션대로 그래프(시간 파형·스펙트럼 등)로 변환한다. */
    @Override
    public Map<String, Object> curves(String mac, String sensorType, Object frames, Map<String, Object> options) {
        return compute(mac, sensorType, frames, "curves", options);
    }

    /** 진동 축 프레임 목록의 FFT→IFFT 왕복 검증 결과를 계산한다. */
    @Override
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
