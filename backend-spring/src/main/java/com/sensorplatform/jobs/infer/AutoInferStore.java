package com.sensorplatform.jobs.infer;

import java.util.List;
import java.util.Map;

/**
 * 초음파 자동 추론 작업({@link AutoInferJob})의 DB 접근 추상 인터페이스.
 */
public interface AutoInferStore {

    record DeviceTarget(String mac, String displayName, boolean autoInferEnabled, Long activeModelId) {}

    record ModelRef(long id, String name, String fileKey, Double threshold, String status) {}

    boolean isGloballyEnabled();

    long getCursor(String cursorKey);

    void setCursor(String cursorKey, long throughId);

    List<Map<String, Object>> fetchStablePacketsAfter(long cursorId, int stableWindowS, int limit);

    DeviceTarget findDevice(String mac);

    ModelRef findModelById(long id);

    ModelRef findDefaultModel();

    long recordAutoInfer(long packetId, ModelRef model, String mac, double score, boolean anomaly);
}
