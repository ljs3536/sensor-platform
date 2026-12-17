package com.sensorplatform.jobs.infer;

import java.util.List;
import java.util.Map;

/**
 * 진동 자동 추론 작업({@link VibAutoInferJob})의 DB 접근 추상 인터페이스 (Phase E).
 */
public interface VibAutoInferStore {

    /** 장치·센서 종류에 지정된 진동 모델(device_active_model + ai_model + device). */
    record Target(String mac, String sensorType, boolean deviceNamed, boolean autoInferEnabled,
                  long modelId, String modelName, String fileKey, Double threshold, String status, String preprocessConfig) {}

    /** {@code app_setting.auto_infer_vib} 원본(없으면 빈 맵). */
    Map<String, Object> vibSettings();

    long getCursor(String cursorKey);

    void setCursor(String cursorKey, long throughId);

    /** 커서 이후 안정구간을 지난 PIEZO·ADXL 패킷(가벼운 열 + {@code age_s}: 삽입 후 경과 초), id 오름차순. */
    List<Map<String, Object>> fetchStableVibPacketsAfter(long cursorId, int stableWindowS, int limit);

    /** PIEZO 패킷 1건의 계산 입력 행. */
    Map<String, Object> loadPacket(long id);

    /** 같은 MAC·set_key의 ADXL 패킷 전체 계산 입력 행(id 오름차순). */
    List<Map<String, Object>> loadSetPackets(String mac, String setKey);

    Target findTarget(String mac, String sensorType);

    /** {@code ai_infer}(vibration, auto) 기록 + {@code device.last_vib_infer_id} 갱신. */
    long recordAutoInfer(long packetId, String setKey, Target target, double score, boolean anomaly, String detailJson);
}
