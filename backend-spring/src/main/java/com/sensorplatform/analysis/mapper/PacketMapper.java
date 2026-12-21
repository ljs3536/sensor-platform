package com.sensorplatform.analysis.mapper;

import com.sensorplatform.analysis.vo.AdxlSetVO;
import com.sensorplatform.analysis.vo.AnalysisPacketVO;
import com.sensorplatform.analysis.vo.AnalysisSearchVO;
import com.sensorplatform.analysis.vo.PacketRefVO;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/**
 * 원본 센서 패킷({@code packet}) 메타데이터 조회 및 데이터 분석용 패킷 목록 MyBatis 매퍼.
 * <p>
 * SQL 정의는 {@code mapper/analysis/PacketMapper.xml}에 위치한다.
 */
@Mapper
public interface PacketMapper {

    /** IDOR 차단 및 센서 종류 검증을 위해 패킷 ID 목록의 {@code (id, mac, sensor_type)}를 일괄 조회한다. */
    List<PacketRefVO> selectPacketRefsByIds(@Param("ids") Collection<Long> ids);

    /** Java DSP 계산 입력: 패킷 원본 행(HEX 포함)을 {@code received_at, id} 순으로 조회한다. DSP 엔진이 열 이름(snake_case) 그대로 읽어 Map으로 둔다. */
    List<Map<String, Object>> selectPacketsForDsp(@Param("ids") Collection<Long> ids);

    /** ADXL 3축(X·Y·Z) 패킷을 동일 수신 시각({@code received_at}) 단위로 묶은 세트 목록을 조회한다. */
    List<AdxlSetVO> selectAdxlSets(AnalysisSearchVO search);

    /** 데이터 분석 화면에서 선택할 단건 패킷 목록(PIEZO·초음파·개별 ADXL)을 최신순으로 조회한다. */
    List<AnalysisPacketVO> selectPacketsForAnalysis(AnalysisSearchVO search);

    /** Phase E: ADXL 세트 키 목록의 X/Y/Z 패킷 전체 열(id 오름차순). */
    List<Map<String, Object>> selectAdxlSetPacketsForDsp(@Param("mac") String mac, @Param("setKeys") Collection<String> setKeys);
}
