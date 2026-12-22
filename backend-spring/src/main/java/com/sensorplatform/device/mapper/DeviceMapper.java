package com.sensorplatform.device.mapper;

import com.sensorplatform.device.vo.DeviceDetailVO;
import com.sensorplatform.device.vo.DeviceSearchVO;
import com.sensorplatform.device.vo.DeviceVO;
import com.sensorplatform.device.vo.VibActiveModelVO;
import com.sensorplatform.model.vo.AiModelVO;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/**
 * 장치({@code device}), 진동 임계값({@code srss_limit}), 진단모델 적용 설정에 대한 MyBatis 매퍼 인터페이스.
 * <p>
 * SQL 정의는 {@code mapper/device/DeviceMapper.xml}에 위치한다.
 */
@Mapper
public interface DeviceMapper {

    /** 조건(이름 유무·센서종류·미배정 여부) 및 사용자 MAC 권한 스코프에 따라 장치 목록을 조회한다. */
    List<DeviceVO> selectDevices(DeviceSearchVO search);

    /** 단일 MAC 장치의 상세 메타·임계값·현장 상태·최근 패킷 정보를 조회한다. */
    DeviceDetailVO findDeviceDetail(@Param("mac") String mac);

    /** 특정 MAC에 누적된 원본 패킷 수를 반환한다(장치 삭제 가능 여부 판단용). */
    long countPacketsByMac(@Param("mac") String mac);

    /** {@code device} 테이블에 해당 MAC 행이 없으면 기본 행을 생성한다(INSERT IGNORE). */
    int ensureDevice(@Param("mac") String mac);

    /** 표시 이름이 있는 장치의 MAC·이름 목록. */
    List<DeviceVO> selectDisplayNames();

    /** 장치 표시 이름({@code display_name})을 갱신한다. */
    int updateDisplayName(@Param("mac") String mac, @Param("displayName") String displayName);

    /** 장치 설치 위치 설명({@code location})을 갱신한다. */
    int updateLocation(@Param("mac") String mac, @Param("location") String location);

    /** 장치 확장 메타데이터 JSON({@code meta})을 갱신한다. */
    int updateMeta(@Param("mac") String mac, @Param("meta") String meta);

    /** 장치에 등록된 설치 사진 파일명({@code photo_file})을 조회한다. */
    String findPhotoFile(@Param("mac") String mac);

    /** 장치 설치 사진 파일명({@code photo_file})을 갱신한다. */
    int updatePhotoFile(@Param("mac") String mac, @Param("photoFile") String photoFile);

    /** 장치 삭제 전 평면도 배치 행({@code sensor_placement})을 삭제한다. */
    int deletePlacementByMac(@Param("mac") String mac);

    /** 장치 삭제 전 현장 실시간 상태 행({@code site_state})을 삭제한다. */
    int deleteSiteStateByMac(@Param("mac") String mac);

    /** 장치 삭제 전 SRSS 임계값 행({@code srss_limit})을 삭제한다. */
    int deleteSrssLimitByMac(@Param("mac") String mac);

    /** 장치 삭제 전 센서 그룹 소속 매핑({@code sensor_group_device})을 삭제한다. */
    int deleteGroupDeviceByMac(@Param("mac") String mac);

    /** {@code device} 테이블에서 해당 MAC 행을 삭제한다. */
    int deleteDevice(@Param("mac") String mac);

    /** 대시보드/현황 표시 여부({@code visible})를 변경한다. */
    int updateVisible(@Param("mac") String mac, @Param("visible") boolean visible);

    /** 센서 종류별 통계 표시 여부 JSON({@code kind_view})을 갱신한다. */
    int updateKindView(@Param("mac") String mac, @Param("kindView") String kindView);

    /** 장치별 진동 SRSS 임계값({@code limit/good/caution})을 UPSERT한다. */
    int upsertSrssLimit(
            @Param("mac") String mac,
            @Param("limitMmS") Double limitMmS,
            @Param("goodMmS") Double goodMmS,
            @Param("cautionMmS") Double cautionMmS);

    /** 모델 적용 검증을 위해 {@code ai_model}의 기본 정보(id, mac, status, is_default)를 조회한다. */
    AiModelVO findModelBasicById(@Param("id") long id);

    /** 장치의 자동 AI 추론 활성화 여부와 적용 모델 ID를 갱신한다. */
    int updateActiveModel(
            @Param("mac") String mac,
            @Param("autoInferEnabled") boolean autoInferEnabled,
            @Param("activeModelId") Long activeModelId);

    /** 장치의 최근 수신 센서 종류({@code last_sensor})를 조회한다. */
    String findLastSensorByMac(@Param("mac") String mac);

    /** 장치에 현재 적용된 진단모델 ID({@code active_model_id})를 조회한다. */
    Long findActiveModelIdByMac(@Param("mac") String mac);

    // ---------------- Phase E 진동 모델 지정 ----------------

    /** 장치의 센서 종류(PIEZO/ADXL)별 진동 모델 지정 목록. */
    List<VibActiveModelVO> selectVibActiveModels(@Param("mac") String mac);

    /** 진동 모델 지정·자동 추론 스위치 저장(있으면 갱신). */
    int upsertVibActiveModel(
            @Param("mac") String mac,
            @Param("sensorType") String sensorType,
            @Param("modelId") long modelId,
            @Param("autoInferEnabled") boolean autoInferEnabled);

    /** 진동 모델 지정 해제(그 센서 종류는 진동 추론을 하지 않음). */
    int deleteVibActiveModel(@Param("mac") String mac, @Param("sensorType") String sensorType);
}
