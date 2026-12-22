package com.sensorplatform.system.service;

import java.util.Map;

/**
 * {@code sensor-ingestor}가 디스크({@code /data/spool/quarantine})에 격리한 불량 레코드 현황을 읽기 전용으로 조회한다.
 * <p>
 * 격리 파일은 DB가 거부한 레코드라 DB에 넣을 수 없으므로 파일로 두고, ingestor 내부 API로 요약만 가져온다.
 */
public interface QuarantineService {

    /**
     * 격리 파일 건수·크기·작업 종류별 건수와 최근 격리 레코드를 조회한다.
     *
     * @param limit 최근 레코드 수(1~100)
     * @return ingestor 응답({@code total}, {@code bytes}, {@code byOp}, {@code files}, {@code recent}, {@code sinceStart}, {@code dir})
     */
    Map<String, Object> summary(int limit);
}
