package com.sensorplatform.dsp;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Function;
import java.util.function.ToDoubleFunction;

/**
 * 계산이 참조하는 저장 설정 출처 (compute의 {@code db} 인자 역할).
 * <p>
 * - 운영: Spring이 app_setting·srss_limit을 읽어 구현({@code DbDspSettings}).
 * - 테스트·DB 순단: {@link #factory()} 공장 기본값.
 */
public interface DspSettings {

    /** {@code load_mems_g_per_lsb}: 저장값(0 &lt; x ≤ 10) 또는 1/256. */
    double gPerLsb();

    /** {@code load_mems_correction}: 검증된 저장값 또는 공장 기본값 (새 사본). */
    Map<String, Object> memsCorrection();

    /** {@code ultrasonic_db.load_config}: 검증된 저장값 또는 공장 기본값. */
    UltrasonicDb.Config ultrasonicDb();

    /** 장치별 SRSS 한계(mm/s) 조회기 (요청 1건 동안 캐시, 실패 시 4.5). */
    ToDoubleFunction<String> limitLookup();

    /**
     * 저장값 조회 함수로 만든 설정 (compute {@code load_*} 와 같은 규칙: 형식 오류·조회 실패면 공장 기본값).
     *
     * @param setting  app_setting 키 → 파싱된 JSON 값(없으면 null)
     * @param limitRow 정규화 MAC(대문자) → 한계 mm/s 값(없으면 null)
     */
    static DspSettings fromSaved(Function<String, Object> setting, Function<String, Object> limitRow) {
        return new DspSettings() {
            @Override
            public double gPerLsb() {
                try {
                    if (setting.apply(Mems.SCALE_SETTING_KEY) instanceof Map<?, ?> saved && saved.containsKey("g_per_lsb")) {
                        double v = Py.toFloat(saved.get("g_per_lsb"));
                        if (Double.isFinite(v) && 0 < v && v <= 10) return v;
                    }
                } catch (RuntimeException ignored) {
                    // 공장 기본값
                }
                return Mems.DEFAULT_G_PER_LSB;
            }

            @Override
            public Map<String, Object> memsCorrection() {
                try {
                    if (setting.apply(Mems.SETTING_KEY) instanceof Map<?, ?> saved && !saved.isEmpty()) return Mems.validate(saved);
                } catch (RuntimeException ignored) {
                    // 공장 기본값
                }
                return Mems.defaults();
            }

            @Override
            public UltrasonicDb.Config ultrasonicDb() {
                try {
                    if (setting.apply(UltrasonicDb.SETTING_KEY) instanceof Map<?, ?> saved && !saved.isEmpty()) {
                        return UltrasonicDb.clean(saved);
                    }
                } catch (RuntimeException ignored) {
                    // 공장 기본값
                }
                return UltrasonicDb.defaultConfig();
            }

            @Override
            public ToDoubleFunction<String> limitLookup() {
                Map<String, Double> cache = new HashMap<>();
                return device -> cache.computeIfAbsent((device == null ? "" : device).strip().toUpperCase(), key -> {
                    if (key.isEmpty()) return Limits.ZONE_LIMIT_DEFAULT;
                    try {
                        Object v = limitRow.apply(key);
                        if (Py.truthy(v)) return Py.toFloat(v);
                    } catch (RuntimeException ignored) {
                        // DB 순단이면 기본값으로 계속 그린다
                    }
                    return Limits.ZONE_LIMIT_DEFAULT;
                });
            }
        };
    }

    /** 공장 기본값만 쓰는 설정 (DB 없음). */
    static DspSettings factory() {
        return new DspSettings() {
            @Override
            public double gPerLsb() {
                return Mems.DEFAULT_G_PER_LSB;
            }

            @Override
            public Map<String, Object> memsCorrection() {
                return Mems.defaults();
            }

            @Override
            public UltrasonicDb.Config ultrasonicDb() {
                return UltrasonicDb.defaultConfig();
            }

            @Override
            public ToDoubleFunction<String> limitLookup() {
                return d -> Limits.ZONE_LIMIT_DEFAULT;
            }
        };
    }
}
