package com.sensorplatform.analysis.service;

import com.sensorplatform.dsp.DspError;
import com.sensorplatform.dsp.DspSettings;
import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * 진동·초음파 신호 계산과 계산 설정 검증·기본값의 단일 창구 (Phase D).
 * <p>
 * Phase D4부터 계산은 {@code com.sensorplatform.dsp} Java 엔진 하나로만 한다. Python과의 수치 일치는
 * 골든 교차 테스트({@code DspGoldenTest}, 408건)로 고정했고, D2 병행 비교 경로(compute 호출)는 sensor-ai에서
 * DSP를 지우면서 함께 제거했다.
 * 계산 오류({@link DspError}, Python ValueError 대응)는 400, 그 밖의 예외는 500으로 바꾼다.
 */
public interface DspService {


    // ---------------------------------------------------------------- 저장 설정
    /**
     * 요청 1건 동안 쓰는 저장 설정. MEMS·PIEZO 보정은 활성 진동 통계 기준({@code stat_profile}), 초음파 dB는
     * {@code app_setting}, 한계는 {@code srss_limit}에서 읽는다. DB 오류면 공장 기본값으로 계속 계산한다.
     */
    DspSettings settings();

    /** 활성 진동 통계 기준의 설정(없으면 {@code null}). */
    Map<String, Object> activeStatProfile();


    /** 패킷 원본 행(received_at, id 순). */
    List<Map<String, Object>> packetRows(Collection<Long> ids);


    // ---------------------------------------------------------------- 공개 계산
    /** 분석·설정 화면 기본값. */
    Map<String, Object> defaults();


    /** 설정 저장 전 검증·정규화 → {@code {ok, kind, value, summary|formula}}. */
    Map<String, Object> validate(String kind, Object value);


    /** 분석 화면 곡선·IFFT 검증. req: packetIds?, groups, options, mode, index. */
    Map<String, Object> vibration(Map<String, Object> req);


    /** 세트/패킷별 속도 RMS 시간 이력. */
    Map<String, Object> history(Map<String, Object> req);


    /** 분석 데이터 ZIP (Base64). */
    Map<String, Object> export(Map<String, Object> req);


    /**
     * 초음파 패킷 크기(M)·추정 dB SPL.
     *
     * @param dbConfig 이번 계산에만 쓸 임시 dB 보정({@code null}이면 저장된 공식 기준). 검증만 하고 저장하지 않는다.
     */
    Map<String, Object> ultrasonic(List<Long> ids, Object dbConfig);


    /** 수신 모니터 프레임 계산(curves) 또는 IFFT 검증(ifft). body: device, sensorType, frames, mode, options. */
    Map<String, Object> frame(Map<String, Object> body);
}
