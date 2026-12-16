package com.sensorplatform.dsp;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 시각 문자열 규칙 (compute와 같은 KST 기준).
 * <p>
 * - {@link #iso}: Python {@code datetime.isoformat(sep=" ")} (마이크로초가 0이면 생략).
 * - {@link #epochMs}: Python {@code datetime.fromisoformat(s).timestamp() * 1000} (시간대 없는 값은 KST).
 * - {@link #dtMs}: MariaDB DATETIME(3) 문자열 {@code YYYY-MM-DD HH:MM:SS.mmm}.
 */
public final class PyTime {

    private PyTime() {}

    public static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final DateTimeFormatter BASE = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final Pattern ISO = Pattern.compile(
        "(\\d{4})-(\\d{2})-(\\d{2})(?:[T ](\\d{2})(?::(\\d{2})(?::(\\d{2})(?:[.,](\\d{1,6}))?)?)?)?"
            + "(?:(Z|[+-]\\d{2}(?::?\\d{2})?(?::?\\d{2})?))?");

    /** DB 시각 값 → Python {@code isoformat(sep=" ")} / {@code str()}. */
    public static String iso(Object value) {
        if (value == null) return "";
        LocalDateTime t = toLdt(value);
        if (t == null) return value.toString();
        String base = t.format(BASE);
        int micros = t.getNano() / 1000;
        return micros == 0 ? base : base + "." + String.format("%06d", micros);
    }

    /** DB 시각 값 → {@code YYYY-MM-DD HH:MM:SS.mmm}. */
    public static String dtMs(Object value) {
        LocalDateTime t = toLdt(value);
        if (t == null) t = parseNaive(String.valueOf(value));
        return t.format(BASE) + "." + String.format("%03d", t.getNano() / 1_000_000);
    }

    /** 정각 버킷 {@code YYYY-MM-DD HH:00:00.000}. */
    public static String hourOf(Object value) {
        LocalDateTime t = toLdt(value);
        if (t != null) return t.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH")) + ":00:00.000";
        String text = String.valueOf(value == null ? "" : value).strip().replace("T", " ");
        if (text.length() < 13) throw new DspError("시각 형식 오류: '" + value + "'");
        return text.substring(0, 13) + ":00:00.000";
    }

    static LocalDateTime toLdt(Object value) {
        if (value instanceof LocalDateTime t) return t;
        if (value instanceof Timestamp ts) return ts.toLocalDateTime();
        if (value instanceof OffsetDateTime o) return o.atZoneSameInstant(KST).toLocalDateTime();
        if (value instanceof java.util.Date d) return LocalDateTime.ofInstant(d.toInstant(), KST);
        return null;
    }

    /** 시간대 없는 KST 시각으로 파싱 (시간대가 있으면 KST로 변환). */
    public static LocalDateTime parseNaive(String text) {
        Matcher m = ISO.matcher(text.strip());
        if (!m.matches()) throw new DspError("Invalid isoformat string: '" + text + "'");
        LocalDateTime t = local(m);
        if (m.group(8) != null) {
            ZoneOffset off = offset(m.group(8));
            t = t.atOffset(off).atZoneSameInstant(KST).toLocalDateTime();
        }
        return t;
    }

    /** {@code fromisoformat(stamp.replace("Z", "+00:00")).timestamp() * 1000.0}. */
    public static double epochMs(String stamp) {
        Matcher m = ISO.matcher(stamp.replace("Z", "+00:00"));
        if (!m.matches()) throw new DspError("Invalid isoformat string: '" + stamp.replace("Z", "+00:00") + "'");
        LocalDateTime t = local(m);
        ZoneOffset off = m.group(8) != null ? offset(m.group(8)) : KST.getRules().getOffset(t);
        long sec = t.toEpochSecond(off);
        int micros = t.getNano() / 1000;
        return (sec + micros / 1e6) * 1000.0;
    }

    private static LocalDateTime local(Matcher m) {
        int y = Integer.parseInt(m.group(1));
        int mo = Integer.parseInt(m.group(2));
        int d = Integer.parseInt(m.group(3));
        int h = m.group(4) == null ? 0 : Integer.parseInt(m.group(4));
        int mi = m.group(5) == null ? 0 : Integer.parseInt(m.group(5));
        int s = m.group(6) == null ? 0 : Integer.parseInt(m.group(6));
        int micros = 0;
        if (m.group(7) != null) {
            String frac = (m.group(7) + "000000").substring(0, 6);
            micros = Integer.parseInt(frac);
        }
        try {
            return LocalDateTime.of(y, mo, d, h, mi, s, micros * 1000);
        } catch (java.time.DateTimeException ex) {
            throw new DspError("Invalid isoformat string: '" + m.group(0) + "'");
        }
    }

    private static ZoneOffset offset(String text) {
        if (text.equals("Z")) return ZoneOffset.UTC;
        String digits = text.substring(1).replace(":", "");
        int hh = Integer.parseInt(digits.substring(0, 2));
        int mm = digits.length() >= 4 ? Integer.parseInt(digits.substring(2, 4)) : 0;
        int ss = digits.length() >= 6 ? Integer.parseInt(digits.substring(4, 6)) : 0;
        int sign = text.charAt(0) == '-' ? -1 : 1;
        return ZoneOffset.ofHoursMinutesSeconds(sign * hh, sign * mm, sign * ss);
    }
}
