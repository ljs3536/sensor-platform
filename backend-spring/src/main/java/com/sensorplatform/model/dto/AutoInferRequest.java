package com.sensorplatform.model.dto;

import com.sensorplatform.common.dto.PatchRequest;
import java.util.LinkedHashMap;
import java.util.Map;
import lombok.Getter;

/** 자동 추론 설정 변경 요청. 초음파 전역 스위치는 {@code enabled}만, 진동 설정은 보낸 항목만 바꾼다. */
@Getter
public class AutoInferRequest extends PatchRequest {

    /** 자동 추론 여부 */
    private Object enabled;

    /** 유휴 판정 SRSS 하한(mm/s, 0 = 끔) */
    private Object minSrssMmS;

    /** ADXL 미완성 세트 대기 시간(초) */
    private Object incompleteGraceS;

    /** 알람으로 볼 연속 이상 횟수 */
    private Object alarmStreak;

    public void setEnabled(Object enabled) {
        this.enabled = enabled;
        mark("enabled");
    }

    public void setMinSrssMmS(Object minSrssMmS) {
        this.minSrssMmS = minSrssMmS;
        mark("minSrssMmS");
    }

    public void setIncompleteGraceS(Object incompleteGraceS) {
        this.incompleteGraceS = incompleteGraceS;
        mark("incompleteGraceS");
    }

    public void setAlarmStreak(Object alarmStreak) {
        this.alarmStreak = alarmStreak;
        mark("alarmStreak");
    }

    /** 현재 설정 위에 보낸 항목만 덮어쓴 값 */
    public Map<String, Object> mergeInto(Map<String, Object> current) {
        Map<String, Object> merged = new LinkedHashMap<>(current);
        if (has("enabled")) merged.put("enabled", enabled);
        if (has("minSrssMmS")) merged.put("minSrssMmS", minSrssMmS);
        if (has("incompleteGraceS")) merged.put("incompleteGraceS", incompleteGraceS);
        if (has("alarmStreak")) merged.put("alarmStreak", alarmStreak);
        return merged;
    }
}
