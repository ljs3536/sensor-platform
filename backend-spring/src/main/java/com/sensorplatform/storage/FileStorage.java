package com.sensorplatform.storage;

import java.nio.file.Path;

/** 평면도 및 센서 사진 파일 저장소 인터페이스 (K8s NFS PVC / MinIO S3 교체 대비). */
public interface FileStorage {

    record StoredFile(byte[] bytes, String mediaType, String fileName) {}

    String saveFloorPlan(long planId, String originalFilename, byte[] data);

    StoredFile loadFloorPlan(String fileName);

    void deleteFloorPlan(String fileName);

    String saveSensorPhoto(String mac, String originalFilename, byte[] data);

    StoredFile loadSensorPhoto(String fileName);

    void deleteSensorPhoto(String fileName);

    Path rootDir();
}
