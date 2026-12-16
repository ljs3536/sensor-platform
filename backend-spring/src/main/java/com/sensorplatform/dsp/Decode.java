package com.sensorplatform.dsp;

import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 진동(PIEZO·ADXL)·초음파(ULTRASONIC) HEX 페이로드 디코딩과 ADXL 3축 세트 묶기 (compute {@code app/decode.py} 이식).
 *
 * - 구형 시리얼 프레임 이스케이프 복원({@code 7D 5E → 7E}, {@code 7D 5D → 7D}).
 * - ADXL 레지스터 샘플링 코드(0x08~0x0F → 25~3200 Hz) 정규화, 빅엔디안 int16 파형.
 * - 초음파 H 프레임: 12바이트 헤더 + 리틀엔디안 float32 320빈 = 1292바이트.
 * - seq 하위 니블 규칙으로 ADXL X/Y/Z 패킷을 완전한 3축 세트로 묶는다.
 */
public final class Decode {

    private Decode() {}

    /** ADXL 레지스터 코드 → Hz. */
    private static final Map<Integer, Double> ADXL_CODE_TO_RATE = Map.of(
        0x08, 25.0, 0x09, 50.0, 0x0A, 100.0, 0x0B, 200.0,
        0x0C, 400.0, 0x0D, 800.0, 0x0E, 1600.0, 0x0F, 3200.0);
    private static final Pattern HEX_ADXL_2CHAR = Pattern.compile("0[89A-Fa-f]");
    public static final int ULTRA_BINS = 320;
    public static final int ULTRA_FRAME_BYTES = 12 + ULTRA_BINS * 4;

    /** 디코드된 진동 파형(Count)과 샘플링 주파수(Hz). */
    public record Vib(double[] samples, double fs) {}

    /** 디코드된 초음파 스펙트럼. */
    public record Ultra(double[] amp, double[] freqKhz, int minKhz, int intervalHz) {
        public Map<String, Object> meta() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("minKhz", minKhz);
            m.put("intervalHz", intervalHz);
            m.put("sample_count", ULTRA_BINS);
            m.put("freq_start_khz", freqKhz[0]);
            m.put("freq_end_khz", freqKhz[freqKhz.length - 1]);
            return m;
        }
    }

    /** MAC 문자열 공백 제거·대문자. */
    public static String normalizeMac(Object value) {
        return Py.strOrEmpty(value).strip().toUpperCase();
    }

    /** HDLC 스타일 이스케이프 복원. */
    public static byte[] unescape(byte[] data) {
        byte[] out = new byte[data.length];
        int j = 0;
        int n = data.length;
        for (int i = 0; i < n; i++) {
            if ((data[i] & 0xFF) == 0x7D && i + 1 < n) {
                int nxt = data[i + 1] & 0xFF;
                if (nxt == 0x5E) {
                    out[j++] = 0x7E;
                    i++;
                    continue;
                }
                if (nxt == 0x5D) {
                    out[j++] = 0x7D;
                    i++;
                    continue;
                }
            }
            out[j++] = data[i];
        }
        byte[] res = new byte[j];
        System.arraycopy(out, 0, res, 0, j);
        return res;
    }

    /** 센서 종류와 원본 샘플레이트 값(Hz 또는 ADXL 코드)을 Hz로. 실패하면 기본값. */
    public static double normalizeSampleRate(String sensorKind, Object value, double defaultRate) {
        try {
            if (value == null || "".equals(value)) return defaultRate;
            String s = Py.str(value).strip();
            if (s.isEmpty()) return defaultRate;
            if ("ADXL".equalsIgnoreCase(String.valueOf(sensorKind))) {
                if (s.toLowerCase().startsWith("0x")) {
                    Integer code = parseHexInt(s.substring(2));
                    if (code != null && ADXL_CODE_TO_RATE.containsKey(code)) return ADXL_CODE_TO_RATE.get(code);
                }
                if (HEX_ADXL_2CHAR.matcher(s).matches()) {
                    int code = Integer.parseInt(s, 16);
                    if (ADXL_CODE_TO_RATE.containsKey(code)) return ADXL_CODE_TO_RATE.get(code);
                }
                double numeric = Py.parseFloat(s);
                if (!Double.isFinite(numeric)) return defaultRate;
                long code = (long) numeric;
                if (numeric == code && ADXL_CODE_TO_RATE.containsKey((int) code) && code == (int) code) {
                    return ADXL_CODE_TO_RATE.get((int) code);
                }
                return numeric;
            }
            return Py.parseFloat(s);
        } catch (RuntimeException ex) {
            return defaultRate;
        }
    }

    private static Integer parseHexInt(String s) {
        try {
            return Integer.parseInt(s.replace("_", ""), 16);
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    /** 공백을 모두 지운 HEX → 바이트. */
    public static byte[] fromHex(String cleaned) {
        int n = cleaned.length() / 2;
        byte[] out = new byte[n];
        for (int i = 0; i < n; i++) {
            int hi = hexVal(cleaned.charAt(2 * i));
            int lo = hexVal(cleaned.charAt(2 * i + 1));
            if (hi < 0 || hi > 15) throw new DspError("non-hexadecimal number found in fromhex() arg at position " + (2 * i));
            if (lo < 0 || lo > 15) throw new DspError("non-hexadecimal number found in fromhex() arg at position " + (2 * i + 1));
            out[i] = (byte) ((hi << 4) | lo);
        }
        return out;
    }

    private static int hexVal(char c) {
        if (c >= '0' && c <= '9') return c - '0';
        if (c >= 'a' && c <= 'f') return c - 'a' + 10;
        if (c >= 'A' && c <= 'F') return c - 'A' + 10;
        return -1;
    }

    private static String clean(Object hex) {
        String s = Py.strOrEmpty(hex);
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!Character.isWhitespace(c)) sb.append(c);
        }
        return sb.toString();
    }

    /**
     * 진동 HEX → 빅엔디안 int16 샘플(Count)과 Fs.
     *
     * @param numSamples 기대 샘플 수(있으면 바이트 길이 검증)
     * @param newProtocol 구형 PIEZO(false)면 바이트 이스케이프 복원
     */
    public static Vib decodeVibrationHex(String sensorKind, Object sensorHex, Object sampleRate, Object numSamples, boolean newProtocol) {
        String cleaned = clean(sensorHex);
        if (cleaned.isEmpty() || cleaned.length() % 2 != 0) {
            throw new DspError(sensorKind + " sensorData HEX 길이 오류");
        }
        byte[] raw = fromHex(cleaned);
        String kind = (sensorKind == null || sensorKind.isEmpty() ? "ADXL" : sensorKind).toUpperCase();
        byte[] restored = ("PIEZO".equals(kind) && !newProtocol) ? unescape(raw) : raw;
        if (restored.length % 2 != 0) {
            throw new DspError(kind + " 바이트 길이가 홀수입니다: " + restored.length);
        }
        if (!isEmptyCount(numSamples)) {
            long expected = Py.toInt(numSamples) * 2;
            if (restored.length != expected) {
                if (raw.length == expected) {
                    restored = raw;
                } else {
                    throw new DspError(kind + " 길이 불일치: restored=" + restored.length + " expected=" + expected);
                }
            }
        }
        double[] samples = new double[restored.length / 2];
        ByteBuffer bb = ByteBuffer.wrap(restored).order(ByteOrder.BIG_ENDIAN);
        for (int i = 0; i < samples.length; i++) samples[i] = bb.getShort();
        double defaultFs = "ADXL".equals(kind) ? 3200.0 : 25600.0;
        double fs = normalizeSampleRate(kind, sampleRate, defaultFs);
        return new Vib(samples, fs);
    }

    private static boolean isEmptyCount(Object v) {
        if (v == null) return true;
        if (v instanceof String s) return s.isEmpty() || s.equals("0");
        if (v instanceof Boolean b) return !b;
        if (v instanceof Number n) {
            if (n instanceof BigDecimal bd) return bd.signum() == 0;
            return n.doubleValue() == 0.0;
        }
        return false;
    }

    /** 초음파 H 프레임 HEX → 320빈 크기(M)·주파수(kHz). */
    public static Ultra decodeUltrasonicHex(Object sensorHex) {
        String cleaned = clean(sensorHex);
        if (cleaned.isEmpty() || cleaned.length() % 2 != 0) {
            throw new DspError("ULTRASONIC sensorData HEX 길이 오류");
        }
        byte[] input = fromHex(cleaned);
        byte[] raw = input.length == ULTRA_FRAME_BYTES ? input : unescape(input);
        if (raw.length != ULTRA_FRAME_BYTES) {
            throw new DspError("초음파 H 프레임 " + raw.length + "바이트 (정상 " + ULTRA_FRAME_BYTES + "바이트)");
        }
        int startKhz = raw[8] & 0xFF;
        int stepHz = raw[9] & 0xFF;
        if (stepHz <= 0) throw new DspError("초음파 주파수 간격 오류: " + stepHz + " Hz");
        double[] amp = new double[ULTRA_BINS];
        ByteBuffer bb = ByteBuffer.wrap(raw, 12, ULTRA_BINS * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < ULTRA_BINS; i++) {
            amp[i] = bb.getFloat();
            if (!Double.isFinite(amp[i])) throw new DspError("초음파 주파수 값에 NaN/Inf가 포함되어 있습니다");
        }
        double inc = stepHz / 1000.0;
        double[] freq = new double[ULTRA_BINS];
        for (int i = 0; i < ULTRA_BINS; i++) freq[i] = (double) startKhz + i * inc;
        return new Ultra(amp, freq, startKhz, stepHz);
    }

    /** seq 하위 4비트(0~15). 판별 불가면 null. */
    public static Integer seqLow(Object seq) {
        if (seq == null || seq instanceof Boolean) return null;
        if (seq instanceof Integer || seq instanceof Long || seq instanceof Short || seq instanceof java.math.BigInteger) {
            long v = ((Number) seq).longValue();
            return v >= 0 ? (int) (v & 15) : null;
        }
        String text = Py.strOrEmpty(seq).strip();
        if (text.isEmpty()) return null;
        if (text.toLowerCase().startsWith("0x")) text = text.substring(2);
        try {
            return (int) (Long.parseLong(text.replace("_", ""), 16) & 15);
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static int axisIndex(String axis) {
        return switch (axis == null ? "" : axis) {
            case "X" -> 0;
            case "Y" -> 1;
            case "Z" -> 2;
            default -> -1;
        };
    }

    /** 이전 패킷과 현재 패킷이 같은 X→Y→Z 세트의 연속인지. */
    public static boolean continuesSet(String lastAxis, Integer lastLow, String axis, Integer low) {
        int prev = axisIndex(lastAxis);
        int idx = axisIndex(axis);
        if (prev < 0 || idx < 0) return false;
        if (lastLow == null || low == null) return false;
        if (idx <= prev) return false;
        return ((lastLow + (idx - prev)) & 15) == low;
    }

    /** id 순 ADXL 행 목록에서 X/Y/Z가 모두 모인 세트만. 각 행은 axis·seq 키를 가진 맵. */
    public static List<Map<String, Map<String, Object>>> groupAdxlCompleteSets(List<Map<String, Object>> rows) {
        List<Map<String, Map<String, Object>>> sets = new ArrayList<>();
        Map<String, Map<String, Object>> current = new LinkedHashMap<>();
        String lastAxis = null;
        Integer lastLow = null;
        for (Map<String, Object> row : rows) {
            String axis = Py.strOrEmpty(row.get("axis")).strip().toUpperCase();
            Integer low = seqLow(row.get("seq"));
            if (!current.isEmpty() && !continuesSet(lastAxis, lastLow, axis, low)) {
                sets.add(current);
                current = new LinkedHashMap<>();
            }
            if (axisIndex(axis) >= 0) {
                current.put(axis, row);
                lastAxis = axis;
                lastLow = low;
            }
        }
        if (!current.isEmpty()) sets.add(current);
        List<Map<String, Map<String, Object>>> out = new ArrayList<>();
        for (Map<String, Map<String, Object>> s : sets) {
            if (s.containsKey("X") && s.containsKey("Y") && s.containsKey("Z")) out.add(s);
        }
        return out;
    }
}
