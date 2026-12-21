package com.sensorplatform.analysis.service;

import java.util.Map;

/**
 * 누적 CSV 폴더 가져오기(ingestor 위임). 응답은 ingestor JSON을 그대로 중계한다(형식은 ingestor가 정함).
 */
public interface CsvImportService {

    /** 진행 상태 */
    Map<String, Object> status();

    /** 비동기 가져오기 시작 */
    Map<String, Object> start();
}
