package com.sensorplatform.analysis.vo;

import java.util.Date;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 데이터 분석 선택 목록의 단건 패킷(PIEZO·초음파·개별 ADXL) */
@Getter
@Setter
@NoArgsConstructor
public class AnalysisPacketVO {

    /** 패킷 ID */
    private Long id;

    /** 수신 시각 */
    private Date receivedAt;

    /** 축 */
    private String axis;

    /** 시퀀스 */
    private String seq;

    /** 틱 */
    private String tick;

    /** 샘플레이트 */
    private Integer sampleRate;

    /** 샘플 수 */
    private Integer sampleCount;

    /** 페이로드 바이트 */
    private Integer payloadBytes;

    /** 수집 소스 */
    private String source;

    /** 초음파 시작 주파수(kHz) */
    private Double minKhz;

    /** 초음파 주파수 간격(Hz) */
    private Double intervalHz;
}
