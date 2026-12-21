package com.sensorplatform.system.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Map;

/**
 * {@code app_setting} 테이블의 키-값 JSON 설정 읽기/쓰기 및 DB JSON 문자열 컬럼 파싱을 담당하는 공통 서비스.
 */
public interface SettingStore {


    /** 저장된 JSON 객체. 없거나 객체가 아니면 null. */
    Map<String, Object> getMap(String key);


    /** 지정된 키의 설정 값을 JSON으로 직렬화해 {@code app_setting}에 UPSERT한다. */
    void put(String key, Object value);


    /** 임의의 객체를 JSON 문자열로 직렬화한다({@code null}이면 빈 객체 {@code "{}"}). */
    String toJson(Object value);


    /** DB JSON 컬럼(문자열) → 객체. 실패 시 원문 유지. */
    Object parseJson(Object raw);


    /** 결과 맵에서 지정한 여러 JSON 문자열 필드를 제자리에서 역직렬화한다. */
    void parseJsonFields(Map<String, Object> row, String... keys);


    /** 내부에서 사용하는 Jackson {@link ObjectMapper} 인스턴스를 반환한다. */
    ObjectMapper mapper();
}
