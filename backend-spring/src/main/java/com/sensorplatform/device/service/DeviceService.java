package com.sensorplatform.device.service;

import com.sensorplatform.common.storage.FileStorage;
import com.sensorplatform.device.dto.DeviceUpdateRequest;
import com.sensorplatform.device.dto.ModelAssignRequest;
import com.sensorplatform.device.dto.SrssLimitRequest;
import com.sensorplatform.device.vo.DeviceDetailVO;
import com.sensorplatform.device.vo.DeviceSearchVO;
import com.sensorplatform.device.vo.DeviceVO;
import com.sensorplatform.device.vo.VibActiveModelVO;
import java.util.List;
import java.util.Map;

/**
 * 장치(device) 프로필·표시 설정·SRSS 평가 구간·모델 지정·설치 사진 관리.
 * 권한(관리자·운영자·MAC 접근) 확인은 컨트롤러가 먼저 하고, 서비스는 정규화된 MAC을 받는다.
 */
public interface DeviceService {

    /** 장치 목록(JSON 컬럼 파싱, 진동 모델 요약 풀기) */
    List<DeviceVO> listDevices(DeviceSearchVO search);

    /** 장치 상세(누적 패킷 수 포함). 없으면 404. */
    DeviceDetailVO getDevice(String mac);

    /** 표시 이름·설치 위치·메타 수정(없는 MAC이면 장치를 만든다). */
    void patchDevice(String mac, DeviceUpdateRequest req);

    /**
     * MAC → 표시 이름(이름이 있는 장치만). 짧게 캐시하고, 이 서비스로 이름을 바꾸면 바로 비운다.
     * 수신 모니터는 ingestor 대신 이 값을 써서 저장한 이름을 바로 보여 준다.
     */
    Map<String, String> displayNames();

    /** 이름 삭제: 패킷이 없으면 장치와 배치·상태·구간·그룹·사진까지 지우고 {@code true}, 있으면 이름만 비우고 {@code false}. */
    boolean deleteDeviceName(String mac);

    /** 현황·통계 표시 여부 */
    void setVisible(String mac, boolean visible);

    /** 종류별 표시 설정 */
    void setKindView(String mac, Map<String, Object> kindView);

    /** SRSS 평가 구간(양호 < 주의 < 위험) 검증·저장 */
    void saveSrssLimit(String mac, SrssLimitRequest req);

    /**
     * 초음파 자동 추론·적용 모델 저장(공용 또는 이 MAC 전용, ready 상태 초음파 모델만).
     *
     * @return 저장된 자동 추론 여부
     */
    boolean saveActiveModel(String mac, ModelAssignRequest req);

    /** 센서 종류별 진동 모델 지정 목록 */
    List<VibActiveModelVO> vibActiveModels(String mac);

    /**
     * 진동 모델 지정·해제(같은 MAC 전용, 같은 센서 종류, ready). 정규화된 센서 종류를 돌려준다.
     */
    String saveVibModel(String mac, ModelAssignRequest req);

    /** 마지막 수신 센서 종류 */
    String lastSensor(String mac);

    /** 초음파 적용 모델 ID(NULL = 기본 모델) */
    Long activeModelId(String mac);

    /** 설치 사진 읽기(없으면 404) */
    FileStorage.StoredFile loadPhoto(String mac);

    /** 설치 사진 저장(이전 파일이 다르면 지움). 저장된 파일명을 돌려준다. */
    String savePhoto(String mac, String originalName, byte[] bytes);

    /** 설치 사진 삭제(없는 장치면 404) */
    void deletePhoto(String mac);
}
