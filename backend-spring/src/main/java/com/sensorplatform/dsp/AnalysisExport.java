package com.sensorplatform.dsp;

import com.sensorplatform.dsp.Packet.Wave;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.ToDoubleFunction;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 분석 데이터 ZIP 내보내기: CSV 4종(UTF-8 BOM, Excel 호환) + analysis_settings.json (compute {@code export_zip} 이식).
 * 계산은 속도 RMS 시간 이력과 같다(세트/패킷마다 독립 Welch PSD).
 */
public final class AnalysisExport {

    private AnalysisExport() {}

    public static final Map<String, String> FILES = new LinkedHashMap<>();
    static {
        FILES.put("acceleration", "acceleration_time_history.csv");
        FILES.put("acc_psd", "averaged_acceleration_psd.csv");
        FILES.put("velocity_psd", "averaged_velocity_psd.csv");
        FILES.put("rms", "velocity_rms_history.csv");
    }
    static final List<String> H_ACCEL = List.of("packet_no", "received_at", "axis", "sample_index", "elapsed_s", "raw_acceleration_g",
        "fft_filtered_acceleration_g");
    static final List<String> H_ACC_PSD = List.of("packet_no", "received_at", "axis", "frequency_hz", "psd_g2_per_hz", "welch_segments_used");
    static final List<String> H_VEL_PSD = List.of("packet_no", "received_at", "axis", "frequency_hz", "psd_mm2_per_s2_per_hz",
        "welch_segments_used");
    static final List<String> H_RMS = List.of("packet_no", "x_received_at", "x_rms_mm_per_s", "y_rms_mm_per_s", "z_rms_mm_per_s",
        "srss_mm_per_s", "srss_limit_mm_per_s", "status", "x_segments", "y_segments", "z_segments");

    /** ZIP 바이트와 요약 메타. */
    public record Result(byte[] data, Map<String, Object> meta) {}

    private record AxisOut(String receivedAt, double[] rawG, double[] filteredG, double fs, double[] f, double[] acc, double[] vel,
                           int used, double rms) {}

    private record PacketOut(String no, String stamp, Map<String, AxisOut> per) {}

    private static String g12(double v) {
        return Py.g(v, 12);
    }

    /** 고른 세트(또는 PIEZO 패킷)의 분석 데이터 ZIP. */
    public static Result exportZip(String sensor, List<Packet> packets, Map<String, Object> options, String device,
                                   ToDoubleFunction<String> limitFor) {
        ToDoubleFunction<String> look = limitFor != null ? limitFor : d -> Limits.ZONE_LIMIT_DEFAULT;
        AnalysisCurves.PsdSettings settings = AnalysisCurves.psdSettings(options);
        if (packets == null || packets.isEmpty()) throw new DspError("내보낼 데이터가 없습니다.");
        List<String> axes = AnalysisCurves.axesOf(sensor);
        Map<String, Object> block = Opts.block(options, "PIEZO".equals(sensor) ? "piezo" : "adxl");
        double toG = "PIEZO".equals(sensor)
            ? 1000.0 * Py.num(block.get("vmax"), 3.89) / Py.num(block.get("amax"), 4096) / Py.num(block.get("sensitivity"), 100)
            : Py.num(block.get("g_per_lsb"), Mems.DEFAULT_G_PER_LSB);
        if (!Double.isFinite(toG) || toG <= 0) throw new DspError("환산 설정 오류");
        Double limitValue = "ADXL".equals(sensor) ? look.applyAsDouble(device) : null;
        AnalysisCurves.WindowBeta wb = AnalysisCurves.psdWindow(sensor, options);
        SignalProc.FilterSpec fk = AnalysisCurves.filterKwargs(block.get("filters"), "FFT");
        List<PacketOut> results = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        int number = 0;
        for (Packet packet : packets) {
            number++;
            String stamp = packet.time();
            if (stamp.isEmpty()) {
                skipped.add(number + ": 수신 시각 없음");
                continue;
            }
            Map<String, AxisOut> per = new LinkedHashMap<>();
            try {
                for (String axis : axes) {
                    Wave w = packet.wave(axis);
                    if (w == null) throw new DspError(axis + " 없음");
                    double[] filtered = SignalProc.spectralFilter(Np.minus(w.raw(), Np.mean(w.raw())), w.fs(), fk);
                    AnalysisCurves.AxisPsd ap = AnalysisCurves.axisPsd(sensor, w, options, settings, "g", settings.target());
                    if (ap.used() < 1 || ap.freq().length < 2) throw new DspError("PSD 구간 부족");
                    double[] vel = VibrationEngine.velocityPsd(ap.freq(), ap.density());
                    double rms = Math.sqrt(Math.max(0.0, Np.sum(vel) * (ap.freq()[1] - ap.freq()[0])));
                    String rat = w.receivedAt() == null || w.receivedAt().isEmpty() ? stamp : w.receivedAt();
                    per.put(axis, new AxisOut(rat, Np.times(w.raw(), toG), Np.times(filtered, toG), w.fs(), ap.freq(), ap.density(),
                        vel, ap.used(), rms));
                }
            } catch (DspError | ArithmeticException ex) {
                skipped.add(number + ": " + ex.getMessage());
                continue;
            }
            results.add(new PacketOut(packet.no(number), stamp, per));
        }
        if (results.isEmpty()) {
            throw new DspError("내보낼 유효한 데이터가 없습니다. " + String.join(" / ", skipped.subList(0, Math.min(3, skipped.size()))));
        }
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(buf, StandardCharsets.UTF_8)) {
            zip.setLevel(6);
            zip.setMethod(ZipOutputStream.DEFLATED);
            // 1) 가속도 시간 이력
            StringBuilder sb = csvStart(H_ACCEL);
            for (PacketOut r : results) {
                for (String a : axes) {
                    AxisOut ax = r.per().get(a);
                    for (int j = 0; j < ax.rawG().length; j++) {
                        csvRow(sb, r.no(), ax.receivedAt(), a, String.valueOf(j), Py.g(j / ax.fs(), 9), g12(ax.rawG()[j]), g12(ax.filteredG()[j]));
                    }
                }
            }
            entry(zip, FILES.get("acceleration"), sb);
            // 2) 가속도 PSD
            sb = csvStart(H_ACC_PSD);
            for (PacketOut r : results) {
                for (String a : axes) {
                    AxisOut ax = r.per().get(a);
                    for (int k = 0; k < ax.f().length; k++) {
                        csvRow(sb, r.no(), ax.receivedAt(), a, g12(ax.f()[k]), g12(ax.acc()[k]), String.valueOf(ax.used()));
                    }
                }
            }
            entry(zip, FILES.get("acc_psd"), sb);
            // 3) 속도 PSD
            sb = csvStart(H_VEL_PSD);
            for (PacketOut r : results) {
                for (String a : axes) {
                    AxisOut ax = r.per().get(a);
                    for (int k = 0; k < ax.f().length; k++) {
                        csvRow(sb, r.no(), ax.receivedAt(), a, g12(ax.f()[k]), g12(ax.vel()[k]), String.valueOf(ax.used()));
                    }
                }
            }
            entry(zip, FILES.get("velocity_psd"), sb);
            // 4) 속도 RMS 이력
            if ("ADXL".equals(sensor)) {
                sb = csvStart(H_RMS);
                for (PacketOut r : results) {
                    double x = r.per().get("X").rms();
                    double y = r.per().get("Y").rms();
                    double z = r.per().get("Z").rms();
                    double srss = Math.sqrt(x * x + y * y + z * z);
                    double lim = limitValue == null ? 0.0 : limitValue;
                    csvRow(sb, r.no(), r.stamp(), g12(x), g12(y), g12(z), g12(srss), g12(lim),
                        limitValue != null && srss > limitValue ? "초과" : "정상",
                        String.valueOf(r.per().get("X").used()), String.valueOf(r.per().get("Y").used()), String.valueOf(r.per().get("Z").used()));
                }
            } else {
                sb = csvStart(List.of("packet_no", "received_at", "vrms_mm_per_s", "segments"));
                for (PacketOut r : results) {
                    AxisOut p = r.per().get("PIEZO");
                    csvRow(sb, r.no(), r.stamp(), g12(p.rms()), String.valueOf(p.used()));
                }
            }
            entry(zip, FILES.get("rms"), sb);
            Map<String, Object> info = new LinkedHashMap<>();
            info.put("data_description", ("ADXL".equals(sensor) ? "ADXL 세트" : "PIEZO 패킷")
                + "별 Welch PSD / 속도 RMS (sensor-platform 내보내기, web_db v073 형식)");
            info.put("device", device);
            info.put("count_exported", results.size());
            info.put("count_requested", packets.size());
            info.put("skipped", skipped);
            info.put("psd_segment_n", settings.segmentText());
            info.put("psd_overlap_percent", settings.overlap());
            info.put("psd_average_target_segments", settings.target());
            info.put("psd_window", wb.name());
            info.put("window_beta", wb.beta());
            info.put("fft_filters", fk.toMap());
            info.put("mems_frequency_sensitivity_correction", "ADXL".equals(sensor) ? AnalysisCurves.correctionMap(options) : null);
            info.put("g_per_unit", toG);
            info.put("srss_limit_mm_per_s", limitValue);
            info.put("time_reference", "received_at (수신 시각, 센서 측정 시각 아님)");
            info.put("psd_description", "세트/패킷마다 Welch PSD를 별도 계산 (서로 평균하지 않음).");
            info.put("velocity_conversion", "Pv[(mm/s)^2/Hz] = Pa[g^2/Hz] * (9806.65 / (2*pi*f))^2, f>0");
            info.put("rms_calculation", "vRMS[mm/s] = sqrt(sum(Pv * delta_f)); SRSS=sqrt(X^2+Y^2+Z^2)");
            ZipEntry je = new ZipEntry("analysis_settings.json");
            zip.putNextEntry(je);
            zip.write(PyJson.pretty(info).getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
        List<String> files = new ArrayList<>(FILES.values());
        files.add("analysis_settings.json");
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("good", results.size());
        meta.put("requested", packets.size());
        meta.put("skipped", skipped);
        meta.put("files", files);
        return new Result(buf.toByteArray(), meta);
    }

    /** {@code compute_analysis_export}: ZIP + 파일명·Base64. */
    public static Map<String, Object> computeAnalysisExport(List<List<Long>> groups, List<Map<String, Object>> rows, Object optionsRaw,
                                                            DspSettings s, LocalDateTime now) {
        VibrationEngine.Loaded l = VibrationEngine.loadPackets(VibrationEngine.groupsOf(null, groups), rows);
        Map<String, Object> options = VibrationEngine.resolveOptions(optionsRaw, s);
        Result r = exportZip(l.sensorType(), l.packets(), options, l.device(), s.limitLookup());
        String stamp = now.format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"));
        Map<String, Object> meta = r.meta();
        meta.put("mac", l.device());
        meta.put("sensorType", l.sensorType());
        meta.put("filename", "analysis_" + l.sensorType().toLowerCase() + "_" + l.device() + "_" + stamp + ".zip");
        meta.put("contentBase64", Base64.getEncoder().encodeToString(r.data()));
        meta.put("size", r.data().length);
        return meta;
    }

    private static StringBuilder csvStart(List<String> header) {
        StringBuilder sb = new StringBuilder("﻿");
        csvRow(sb, header.toArray(new String[0]));
        return sb;
    }

    private static void csvRow(StringBuilder sb, String... fields) {
        for (int i = 0; i < fields.length; i++) {
            if (i > 0) sb.append(',');
            String f = fields[i];
            if (f.indexOf(',') >= 0 || f.indexOf('"') >= 0 || f.indexOf('\r') >= 0 || f.indexOf('\n') >= 0) {
                sb.append('"').append(f.replace("\"", "\"\"")).append('"');
            } else {
                sb.append(f);
            }
        }
        sb.append("\r\n");
    }

    private static void entry(ZipOutputStream zip, String name, StringBuilder content) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(content.toString().getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }
}
