package com.sensorplatform.analysis.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.sensorplatform.analysis.vo.AdxlSetVO;
import com.sensorplatform.analysis.vo.AnalysisPacketVO;
import java.util.List;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 데이터 분석 수신 세트(ADXL) 또는 패킷(PIEZO·초음파) 목록 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@Getter
@Setter
@NoArgsConstructor
public class AnalysisSetsResponse {

    /** MAC */
    private String mac;

    /** 센서 종류 */
    private String sensorType;

    /** ADXL 세트(ADXL일 때만) */
    private List<AdxlSetVO> sets;

    /** 단건 패킷(PIEZO·초음파일 때만) */
    private List<AnalysisPacketVO> packets;
}
