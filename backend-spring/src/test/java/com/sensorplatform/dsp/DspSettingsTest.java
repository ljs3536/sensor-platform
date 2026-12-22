package com.sensorplatform.dsp;

import static org.assertj.core.api.Assertions.assertThat;

import com.sensorplatform.monitor.service.MonitorService;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** 공식 보정값의 단일 출처(활성 통계 기준) 규칙. */
class DspSettingsTest {

    private static DspSettings legacy() {
        Map<String, Object> saved = Map.of(
            Mems.SCALE_SETTING_KEY, Map.of("g_per_lsb", 0.002),
            Mems.SETTING_KEY, Map.of("frequency_divisor", 1.5));
        return DspSettings.fromSaved(saved::get, mac -> null);
    }

    @Test
    void activeProfileWinsOverLegacySetting() {
        Map<String, Object> correction = Mems.defaults();
        correction.put("frequency_divisor", 1.2);
        DspSettings s = DspSettings.withStatProfile(
            Map.of("g_per_lsb", 0.004, "correction", correction, "piezo", Map.of("vmax", 5.0, "amax", 2048, "sensitivity", 50)),
            legacy());

        assertThat(s.gPerLsb()).isEqualTo(0.004);
        assertThat(s.memsCorrection()).containsEntry("frequency_divisor", 1.2);

        Map<String, Object> defaults = VibrationEngine.defaultAnalysisOptions(s);
        assertThat(Opts.map(defaults.get("adxl"))).containsEntry("g_per_lsb", 0.004);
        assertThat(Opts.map(defaults.get("piezo")))
            .containsEntry("vmax", 5.0).containsEntry("amax", 2048.0).containsEntry("sensitivity", 50.0);
    }

    @Test
    void legacySettingIsOnlyUsedWithoutProfile() {
        assertThat(DspSettings.withStatProfile(null, legacy()).gPerLsb()).isEqualTo(0.002);
        // 통계 기준에 없거나 잘못된 항목만 예전 값·공장 기본값으로 채운다
        DspSettings partial = DspSettings.withStatProfile(Map.of("g_per_lsb", 99, "piezo", Map.of("vmax", "x")), legacy());
        assertThat(partial.gPerLsb()).isEqualTo(0.002);
        assertThat(partial.memsCorrection()).containsEntry("frequency_divisor", 1.5);
        assertThat(partial.piezo()).isEqualTo(VibrationEngine.defaultStatPiezo());
    }

    @Test
    void monitorViewKeepsDisplayOptionsButDropsCalibration() {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("fft_log_x", true);
        view.put("adxl", Map.of("window", "Hann", "g_per_lsb", 0.1, "correction", Map.of("low_hz", 1)));
        view.put("piezo", Map.of("fft_unit", "g", "vmax", 1, "amax", 1, "sensitivity", 1));

        Map<String, Object> out = MonitorService.withoutCalibration(view);

        assertThat(out).containsEntry("fft_log_x", true)
            .containsEntry("adxl", Map.of("window", "Hann"))
            .containsEntry("piezo", Map.of("fft_unit", "g"));
    }
}
