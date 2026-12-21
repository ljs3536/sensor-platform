package com.sensorplatform.common.support;

import com.sensorplatform.common.error.ApiException;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 요청 본문({@link Map}) 및 쿼리 파라미터의 값 변환·정규화·검증을 담당하는 공통 유틸리티 클래스.
 * <p>
 * 형식 오류나 범위 위반이 발생하면 {@link ApiException#badRequest(String)}를 발생시켜
 * 일관된 400 {@code ProblemDetail} 응답으로 변환한다.
 */
public final class Values {

    /** MAC 표기: 대문자 HEX·구분자(:-_) 1~32자. DB CHECK(mac = UPPER(mac))와 VARCHAR(32)를 앞에서 막는다. */
    private static final Pattern MAC_PATTERN = Pattern.compile("^[0-9A-Z:_-]{1,32}$");
    /** 밀리초 포함 표준 일시 포맷({@code yyyy-MM-dd HH:mm:ss.SSS}). */
    private static final DateTimeFormatter DT_MS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");

    private Values() {}

    /** 임의의 객체를 앞뒤 공백이 제거된 문자열로 변환한다({@code null}이면 빈 문자열). */
    public static String str(Object v) {
        return v == null ? "" : String.valueOf(v).trim();
    }

    /**
     * Boolean·Number·문자열 값을 불리언으로 해석한다.
     *
     * @param v   입력 값
     * @param def {@code null} 또는 빈 문자열일 때의 기본값
     * @return 해석된 불리언 값
     */
    public static boolean bool(Object v, boolean def) {
        if (v == null) return def;
        if (v instanceof Boolean b) return b;
        if (v instanceof Number n) return n.intValue() != 0;
        String s = String.valueOf(v).trim().toLowerCase();
        if (s.isEmpty()) return def;
        return !(s.equals("0") || s.equals("false") || s.equals("off") || s.equals("no"));
    }

    /** 선택적 정수 값을 파싱한다(비어 있으면 {@code null}, 정수가 아니면 400 예외). */
    public static Long optLong(Object v, String name) {
        if (v == null || str(v).isEmpty()) return null;
        if (v instanceof Number n) return n.longValue();
        try {
            return Long.parseLong(str(v));
        } catch (NumberFormatException ex) {
            throw ApiException.badRequest(name + "는 정수여야 합니다.");
        }
    }

    /** 필수 정수 값을 파싱한다(누락 또는 형식 오류 시 400 예외). */
    public static long reqLong(Object v, String name) {
        Long out = optLong(v, name);
        if (out == null) throw ApiException.badRequest(name + " 값이 필요합니다.");
        return out;
    }

    /** 선택적 실수 값을 파싱하고 유한수({@code Double.isFinite}) 여부를 검증한다. */
    public static Double optDouble(Object v, String name) {
        if (v == null || str(v).isEmpty()) return null;
        double d;
        if (v instanceof Number n) {
            d = n.doubleValue();
        } else {
            try {
                d = Double.parseDouble(str(v));
            } catch (NumberFormatException ex) {
                throw ApiException.badRequest(name + "는 숫자여야 합니다.");
            }
        }
        if (!Double.isFinite(d)) throw ApiException.badRequest(name + "는 유한한 숫자여야 합니다.");
        return d;
    }

    /** 정수 값을 파싱하고 {@code [min, max]} 범위를 검증한다(누락 시 {@code def} 반환). */
    public static int intInRange(Object v, String name, int def, int min, int max) {
        Long l = optLong(v, name);
        if (l == null) return def;
        if (l < min || l > max) throw ApiException.badRequest(name + "는 " + min + "~" + max + " 범위여야 합니다.");
        return l.intValue();
    }

    /** 컬렉션에서 정수 목록을 파싱한다(중복 제거 및 입력 순서 유지). */
    public static List<Long> longList(Object v, String name) {
        LinkedHashSet<Long> out = new LinkedHashSet<>();
        if (v instanceof Collection<?> list) {
            for (Object item : list) {
                Long l = optLong(item, name);
                if (l != null) out.add(l);
            }
        } else if (v != null && !str(v).isEmpty()) {
            throw ApiException.badRequest(name + "는 배열이어야 합니다.");
        }
        return new ArrayList<>(out);
    }

    /** 비밀번호 규칙: 8자 이상, UTF-8 72바이트 이하(BCrypt는 72바이트 뒤를 무시하므로 그 이상은 거절). */
    public static void checkPassword(String pw, String label) {
        if (pw == null || pw.length() < 8) {
            throw ApiException.badRequest(label + "는 8자 이상이어야 합니다.");
        }
        if (pw.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 72) {
            throw ApiException.badRequest(label + "는 72바이트(영문 72자, 한글 24자) 이하여야 합니다.");
        }
    }

    /** MAC 주소 문자열을 트림하고 대문자로 정규화한다. */
    public static String normalizeMac(String raw) {
        return raw == null ? "" : raw.trim().toUpperCase();
    }

    /** MAC 정규화 + 형식 검증. 빈 값이면 400. */
    public static String requireMac(Object raw) {
        String mac = normalizeMac(raw == null ? null : String.valueOf(raw));
        if (mac.isEmpty()) throw ApiException.badRequest("MAC 주소가 필요합니다.");
        if (!MAC_PATTERN.matcher(mac).matches()) {
            throw ApiException.badRequest("MAC 형식이 올바르지 않습니다: " + (mac.length() > 40 ? mac.substring(0, 40) : mac));
        }
        return mac;
    }

    /** 컬렉션에서 MAC 목록을 추출·정규화·검증한다(중복 제거 및 순서 유지). */
    public static List<String> macList(Object raw) {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        if (raw instanceof Collection<?> list) {
            for (Object item : list) {
                if (item == null || str(item).isEmpty()) continue;
                out.add(requireMac(item));
            }
        }
        return new ArrayList<>(out);
    }

    /** SQL IN 절 자리표시자 "?,?,?". */
    public static String marks(int n) {
        return String.join(",", Collections.nCopies(Math.max(1, n), "?"));
    }

    /** 'YYYY-MM-DD', 'YYYY-MM-DDTHH:mm', 'YYYY-MM-DD HH:mm:ss' 등 → DB 비교용 문자열. end=true면 범위 끝을 포함하도록 채운다. */
    public static String dateParam(String raw, boolean end, String name) {
        String s = str(raw).replace('T', ' ');
        if (s.isEmpty()) return null;
        if (!s.matches("^\\d{4}-\\d{2}-\\d{2}( \\d{2}(:\\d{2}(:\\d{2}(\\.\\d{1,3})?)?)?)?$")) {
            throw ApiException.badRequest(name + " 형식은 YYYY-MM-DD[THH:mm[:ss]]여야 합니다.");
        }
        // 날짜·시·분 단위까지만 들어온 경우 시작(00:00:00.000) 또는 종료(23:59:59.999) 경계로 보정한다.
        if (s.length() == 10) return s + (end ? " 23:59:59.999" : " 00:00:00.000");
        if (s.length() == 13) return s + (end ? ":59:59.999" : ":00:00.000");
        if (s.length() == 16) return s + (end ? ":59.999" : ":00.000");
        return s;
    }

    /** {@link LocalDateTime}을 {@code yyyy-MM-dd HH:mm:ss.SSS} 형식 문자열로 포맷한다. */
    public static String fmt(LocalDateTime dt) {
        return dt == null ? null : dt.format(DT_MS);
    }

    /** {@link LocalDateTime}, JDBC {@link Timestamp}, {@link java.util.Date}(VO 날짜), ISO/공백 구분 문자열을 {@link LocalDateTime}으로 안전 변환한다. */
    public static LocalDateTime toLdt(Object v) {
        if (v == null) return null;
        if (v instanceof LocalDateTime ldt) return ldt;
        if (v instanceof Timestamp ts) return ts.toLocalDateTime();
        if (v instanceof java.util.Date d) return LocalDateTime.ofInstant(d.toInstant(), java.time.ZoneId.systemDefault());
        String s = str(v).replace(' ', 'T');
        if (s.isEmpty()) return null;
        try {
            return LocalDateTime.parse(s);
        } catch (Exception ex) {
            return null;
        }
    }

    /** 임의의 객체를 {@link Double}로 안전 변환한다(변환 실패 시 {@code null}). */
    public static Double toDouble(Object v) {
        if (v == null) return null;
        if (v instanceof Number n) return n.doubleValue();
        try {
            return Double.parseDouble(String.valueOf(v));
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    /** 임의의 객체를 {@code long}으로 안전 변환한다(실패 시 기본값 {@code def} 반환). */
    public static long toLongOr(Object v, long def) {
        if (v instanceof Number n) return n.longValue();
        try {
            return v == null ? def : Long.parseLong(String.valueOf(v));
        } catch (NumberFormatException ex) {
            return def;
        }
    }

    /** 객체를 {@code Map<String, Object>}로 안전 캐스팅한다(맵이 아니면 {@code null}). */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> asMap(Object v) {
        return v instanceof Map<?, ?> m ? (Map<String, Object>) m : null;
    }
}
