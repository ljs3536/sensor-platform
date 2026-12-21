package com.sensorplatform.common.storage;

import java.nio.file.Path;

/**
 * 현장 평면도 및 센서 설치 사진 파일의 저장·조회·삭제를 추상화한 스토리지 인터페이스.
 * <p>
 * 기본 구현은 로컬 파일시스템({@link LocalFileStorage})이며, 향후 K8s NFS PVC나 MinIO/S3 오브젝트 스토리지로
 * 교체할 수 있도록 도메인 계층과 저장소 구현을 분리한다.
 */
public interface FileStorage {

    /**
     * 스토리지에서 읽어온 바이너리 파일과 MIME 타입·파일명을 담는 레코드.
     *
     * @param bytes     파일 원본 바이트 배열
     * @param mediaType HTTP 응답에 사용할 Content-Type
     * @param fileName  저장된 파일명
     */
    record StoredFile(byte[] bytes, String mediaType, String fileName) {}

    /** 평면도 이미지를 검증·저장하고 저장된 파일명을 반환한다. */
    String saveFloorPlan(long planId, String originalFilename, byte[] data);

    /** 저장된 평면도 이미지를 조회한다. */
    StoredFile loadFloorPlan(String fileName);

    /** 저장된 평면도 이미지를 삭제한다(파일이 없으면 무시). */
    void deleteFloorPlan(String fileName);

    /** 센서 설치 사진을 검증·저장하고 저장된 파일명을 반환한다. */
    String saveSensorPhoto(String mac, String originalFilename, byte[] data);

    /** 저장된 센서 설치 사진을 조회한다. */
    StoredFile loadSensorPhoto(String fileName);

    /** 저장된 센서 설치 사진을 삭제한다(파일이 없으면 무시). */
    void deleteSensorPhoto(String fileName);

    /** 파일 스토리지의 루트 디렉터리 경로를 반환한다. */
    Path rootDir();
}
