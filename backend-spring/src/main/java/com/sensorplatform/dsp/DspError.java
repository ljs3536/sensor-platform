package com.sensorplatform.dsp;

/**
 * 계산 입력·설정이 잘못되었을 때의 오류 (Python {@code ValueError}에 해당).
 * <p>
 * 화면 API에서는 400(BAD_REQUEST)으로, 통계·추론 작업에서는 해당 패킷/세트만 건너뛰는 사유로 쓴다.
 * 메시지는 기존 compute(Python) 문구와 같게 유지한다(화면 표시 문구가 바뀌지 않도록).
 */
public class DspError extends RuntimeException {

    public DspError(String message) {
        super(message);
    }
}
