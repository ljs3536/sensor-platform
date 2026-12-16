package com.sensorplatform.dsp;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 계산 단위 패킷: 축 이름({@code PIEZO} 또는 {@code X/Y/Z}) → 파형, 그리고 메타(수신 시각·순번·packet id).
 * <p>
 * 목록 순서(0 = 최신)를 유지하며, ADXL은 X/Y/Z 세 패킷이 한 묶음이다.
 */
public final class Packet {

    /** 디코드된 단일 축 파형 (Count, Hz). */
    public record Wave(double[] raw, double fs, String receivedAt, Long packetId) {}

    public final Map<String, Wave> waves = new LinkedHashMap<>();
    public String receivedAt = "";
    public Object no;
    public List<Long> ids = new ArrayList<>();

    public Wave wave(String axis) {
        return waves.get(axis);
    }

    public boolean hasXyz() {
        return waves.containsKey("X") && waves.containsKey("Y") && waves.containsKey("Z");
    }

    /** {@code packet_no(packet, default)}. */
    public String no(int def) {
        return Py.truthy(no) ? Py.str(no) : String.valueOf(def);
    }

    /** {@code packet_time(packet)}. */
    public String time() {
        return receivedAt == null ? "" : receivedAt;
    }
}
