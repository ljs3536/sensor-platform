package com.sensorplatform.model.service;

import com.sensorplatform.common.dto.ItemsResponse;
import com.sensorplatform.common.dto.PageResponse;
import com.sensorplatform.common.security.AppUserPrincipal;
import com.sensorplatform.model.dto.ModelStatusResponse;
import com.sensorplatform.model.dto.SampleIdListResponse;
import com.sensorplatform.model.dto.TrainStatusResponse;
import com.sensorplatform.model.vo.InferHistorySearchVO;
import com.sensorplatform.model.vo.InferHistoryVO;
import com.sensorplatform.model.vo.ModelDetailVO;
import com.sensorplatform.model.vo.ModelListItemVO;
import com.sensorplatform.model.vo.ModelPacketVO;
import com.sensorplatform.model.vo.SampleSearchVO;
import com.sensorplatform.model.vo.UltraPacketVO;
import com.sensorplatform.model.vo.VibSampleInferVO;
import com.sensorplatform.model.vo.VibSampleVO;
import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * 진단모델 화면 조회(상태·모델 목록·상세·학습 대상 표본·추론 이력)와 수동 추론 이력 삭제.
 * 학습·추론·모델 변경은 {@link ModelService}, {@link VibModelService}가 맡는다.
 */
public interface ModelQueryService {

    /** 일괄 선택용 ID 목록 최대 건수 */
    int IDS_LIMIT = 5000;

    /** AI 서버 상태, 전역 자동 추론 스위치, 기본 모델, 진행 중 학습 */
    ModelStatusResponse status();

    /** 전역 초음파 자동 추론 스위치 저장 */
    void saveAutoInfer(boolean enabled);

    /** 초음파 패킷 목록 페이지(최신 추론 결과 포함) */
    PageResponse<UltraPacketVO> listUltraPackets(SampleSearchVO search, int page, int size);

    /** 초음파 패킷 일괄 선택용 [ID, 수신 시각] 목록 */
    SampleIdListResponse listUltraPacketIds(SampleSearchVO search);

    /** 초음파 패킷 1건의 스펙트럼 계산 결과(계산 엔진 출력이라 Map)와 추론 이력 */
    Map<String, Object> packetDetail(long packetId, String mac);

    /**
     * 모델 목록. {@code mac}이 있으면 그 장치 기준 목록에 현재 적용 모델({@code activeModelId}, {@code vibActive})을 덧붙인다.
     *
     * @param mac    정규화된 MAC(빈 문자열 = 장치 지정 없음)
     * @param domain ultrasonic/vibration, NULL이면 전체
     */
    ItemsResponse<ModelListItemVO> listModels(AppUserPrincipal user, String mac, String domain);

    /** 모델 상세(점수 분포·학습 패킷 수·적용 장치·추론 통계). 접근 권한을 확인한다. */
    ModelDetailVO modelDetail(AppUserPrincipal user, long id);

    /** 모델 학습 패킷 */
    List<ModelPacketVO> modelPackets(long id);

    /** 학습 상태(학습 중이면 AI 서버와 동기화하고 실행 여부를 함께 준다). */
    TrainStatusResponse trainStatus(AppUserPrincipal user, long id);

    /** 추론 이력 페이지 */
    PageResponse<InferHistoryVO> listInferHistory(InferHistorySearchVO search, int page, int size);

    /** 수동 추론 이력 삭제(자동 이력은 보호). 삭제 건수를 돌려준다. */
    int deleteManualHistory(Collection<Long> ids, String mac, Long modelId, String domain, boolean isAdmin, Collection<String> allowedMacs);

    /** 진동 표본(PIEZO 패킷 / ADXL 세트) 페이지 */
    PageResponse<VibSampleVO> listVibSamples(SampleSearchVO search, int page, int size);

    /** 진동 표본 일괄 선택용 [표본 키, 수신 시각] 목록 */
    SampleIdListResponse listVibSampleIds(SampleSearchVO search);

    /** 진동 표본 1건의 추론 이력(ADXL은 setKey, PIEZO는 packetId) */
    List<VibSampleInferVO> vibSampleHistory(String mac, Long packetId, String setKey);
}
