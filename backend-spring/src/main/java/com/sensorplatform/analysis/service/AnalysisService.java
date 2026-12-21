package com.sensorplatform.analysis.service;

import com.sensorplatform.analysis.dto.AnalysisRequest;
import com.sensorplatform.analysis.dto.AnalysisSetsResponse;
import com.sensorplatform.analysis.dto.MemsCorrectionRequest;
import com.sensorplatform.common.dto.OkResponse;
import com.sensorplatform.common.security.AppUserPrincipal;
import java.util.Map;

/**
 * 데이터 분석 화면 업무: 수신 세트·패킷 목록, 진동 계산 요청 검증, 초음파 dB·MEMS 보정 설정.
 * <p>
 * 신호 계산 자체와 계산 결과(중첩이 깊은 계산 엔진 출력)는 {@link DspService}가 맡고 Map으로 돌려준다.
 */
public interface AnalysisService {

    /** 설정 키: 초음파 dB SPL 환산 보정 */
    String KEY_ULTRASONIC_DB = "ultrasonic_db";
    /** 설정 키: MEMS 주파수·감도 보정 */
    String KEY_MEMS_CORRECTION = "mems_correction";
    /** 설정 키: MEMS g/LSB 스케일 */
    String KEY_MEMS_SCALE = "mems_lsb_scale";

    /**
     * 수신 세트(ADXL 3축 묶음) 또는 개별 패킷(PIEZO/ULTRASONIC) 목록. MAC 권한은 컨트롤러가 먼저 확인한다.
     * {@code sensorType}이 비면 장치의 마지막 센서 종류로 정한다.
     */
    AnalysisSetsResponse listSets(String mac, String sensorType, String start, String end, String source, int limit);

    /**
     * 진동 계산 입력을 검증해 계산 엔진 요청 본문({@code packetIds}, {@code groups}, {@code options})을 만든다.
     * 모든 패킷은 권한 안의 한 MAC·한 종류여야 한다.
     */
    Map<String, Object> vibrationRequest(AppUserPrincipal user, AnalysisRequest body, boolean groupsRequired);

    /** 초음파 dB SPL 보정 설정과 계산 공식(계산 엔진 장애 시 저장값으로 대신). */
    Map<String, Object> getUltrasonicDb();

    /** 초음파 dB SPL 보정 저장 후 초음파 통계 재집계를 비동기로 시작한다(감사 로그 기록). */
    OkResponse saveUltrasonicDb(AppUserPrincipal user, Map<String, Object> body, String ip);

    /** MEMS 보정·g/LSB 스케일(계산 엔진 장애 시 저장값으로 대신). */
    Map<String, Object> getMemsCorrection();

    /** MEMS 보정·g/LSB 스케일 검증·저장(감사 로그 기록) */
    OkResponse saveMemsCorrection(AppUserPrincipal user, MemsCorrectionRequest req, String ip);
}
