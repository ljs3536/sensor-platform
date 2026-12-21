package com.sensorplatform.system.service;

/** 헬스체크: DB 연결 확인. */
public interface HealthService {

    /** DB 핑. 실패하면 예외를 그대로 던진다. */
    void pingDatabase();
}
