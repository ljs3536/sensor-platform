package com.sensorplatform.device.event;

/**
 * 장치 표시 이름이 바뀌었음(지정·변경·삭제)을 알리는 이벤트.
 * 이름 캐시를 비우고, 열린 수신 모니터 화면에 새 이름을 바로 보내는 데 쓴다.
 *
 * @param mac 이름이 바뀐 장치 MAC(정규화)
 */
public record DeviceNameChangedEvent(String mac) {}
