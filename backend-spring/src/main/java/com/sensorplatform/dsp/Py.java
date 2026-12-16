package com.sensorplatform.dsp;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.util.Collection;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Python 숫자 서식·변환 규칙을 그대로 옮긴 도우미.
 * <p>
 * 화면 문구(계산식·정보 칩)와 반올림 값이 기존 compute(Python)와 글자 하나까지 같아야 하므로
 * {@code format(x, "g")}, {@code round(x, n)}, {@code float(str)} 의미를 그대로 구현한다.
 * 반올림은 모두 "이진 실수의 정확한 값" 기준 HALF_EVEN(파이썬과 동일)이다.
 */
public final class Py {

    private Py() {}

    private static final Pattern FLOAT_RE = Pattern.compile(
        "[+-]?(?:(?:\\d(?:_?\\d)*(?:\\.(?:\\d(?:_?\\d)*)?)?|\\.\\d(?:_?\\d)*)(?:[eE][+-]?\\d(?:_?\\d)*)?|inf|infinity|nan)",
        Pattern.CASE_INSENSITIVE);
    private static final Pattern INT_RE = Pattern.compile("[+-]?\\d(?:_?\\d)*");

    // ------------------------------------------------------------------ 변환
    /** Python {@code float(value)}. 변환 불가면 DspError(ValueError/TypeError). */
    public static double toFloat(Object value) {
        if (value == null) {
            throw new DspError("float() argument must be a string or a real number, not 'NoneType'");
        }
        if (value instanceof Boolean b) return b ? 1.0 : 0.0;
        if (value instanceof Number n) return n.doubleValue();
        if (value instanceof CharSequence cs) return parseFloat(cs.toString());
        throw new DspError("float() argument must be a string or a real number, not '" + typeName(value) + "'");
    }

    /** Python {@code float(str)} 문법(공백 허용, inf/nan, 밑줄 구분)으로 파싱한다. */
    public static double parseFloat(String raw) {
        String s = asciiDigits(raw).strip();
        boolean digit = false;
        for (int i = 0; i < s.length(); i++) {
            if (Character.isDigit(s.charAt(i))) { digit = true; break; }
        }
        String lower = s.toLowerCase();
        String body = lower.startsWith("+") || lower.startsWith("-") ? lower.substring(1) : lower;
        boolean special = body.equals("inf") || body.equals("infinity") || body.equals("nan");
        if (s.isEmpty() || (!digit && !special) || !FLOAT_RE.matcher(s).matches()) {
            throw new DspError("could not convert string to float: '" + raw + "'");
        }
        if (special) {
            boolean neg = lower.startsWith("-");
            if (body.equals("nan")) return Double.NaN;
            return neg ? Double.NEGATIVE_INFINITY : Double.POSITIVE_INFINITY;
        }
        return Double.parseDouble(s.replace("_", ""));
    }

    /** Python {@code int(value)} (실수는 0 방향 절삭, 문자열은 정수 문법만). */
    public static long toInt(Object value) {
        if (value == null) {
            throw new DspError("int() argument must be a string, a bytes-like object or a real number, not 'NoneType'");
        }
        if (value instanceof Boolean b) return b ? 1 : 0;
        if (value instanceof Number n) {
            double d = n.doubleValue();
            if (value instanceof Double || value instanceof Float || value instanceof BigDecimal) {
                if (Double.isNaN(d)) throw new DspError("cannot convert float NaN to integer");
                if (Double.isInfinite(d)) throw new DspError("cannot convert float infinity to integer");
                return (long) d;
            }
            return n.longValue();
        }
        String s = asciiDigits(value.toString()).strip();
        if (!INT_RE.matcher(s).matches()) {
            throw new DspError("invalid literal for int() with base 10: '" + value + "'");
        }
        return Long.parseLong(s.replace("_", "").replace("+", ""));
    }

    /** Python 처럼 유니코드 십진 숫자(예: 아라비아 숫자)를 ASCII 숫자로 바꾼다. */
    static String asciiDigits(String s) {
        StringBuilder sb = null;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c > 127 && Character.getType(c) == Character.DECIMAL_DIGIT_NUMBER) {
                if (sb == null) sb = new StringBuilder(s);
                sb.setCharAt(i, (char) ('0' + Character.digit(c, 10)));
            }
        }
        return sb == null ? s : sb.toString();
    }

    /** {@code int(float(value))} 형태(문자열 "4096.0"도 허용). */
    public static long intOfFloat(Object value) {
        double d = toFloat(value);
        if (Double.isNaN(d)) throw new DspError("cannot convert float NaN to integer");
        if (Double.isInfinite(d)) throw new DspError("cannot convert float infinity to integer");
        return (long) d;
    }

    /** Python 참/거짓 판정({@code bool(value)}). */
    public static boolean truthy(Object value) {
        if (value == null) return false;
        if (value instanceof Boolean b) return b;
        if (value instanceof Number n) return n.doubleValue() != 0.0 || Double.isNaN(n.doubleValue());
        if (value instanceof CharSequence cs) return cs.length() > 0;
        if (value instanceof Collection<?> c) return !c.isEmpty();
        if (value instanceof Map<?, ?> m) return !m.isEmpty();
        return true;
    }

    /** analysis 옵션의 on/off 값: None이면 기본값, 문자열 '0/false/off/no/빈칸'은 거짓. */
    public static boolean flag(Object value, boolean def) {
        if (value == null) return def;
        if (value instanceof Boolean b) return b;
        String t = str(value).strip().toLowerCase();
        return !(t.equals("0") || t.equals("false") || t.equals("off") || t.equals("no") || t.isEmpty());
    }

    public static boolean flag(Object value) {
        return flag(value, false);
    }

    /** 유한 실수로 변환, 실패·NaN·Inf면 기본값 ({@code _num}). */
    public static double num(Object value, double def) {
        try {
            double n = toFloat(value);
            return Double.isFinite(n) ? n : def;
        } catch (DspError | NumberFormatException ex) {
            return def;
        }
    }

    /** Python {@code str(value)}. */
    public static String str(Object value) {
        if (value == null) return "None";
        if (value instanceof Boolean b) return b ? "True" : "False";
        if (value instanceof Double || value instanceof Float) return repr(((Number) value).doubleValue());
        if (value instanceof BigDecimal bd) return bd.toPlainString();
        return value.toString();
    }

    /** {@code str(x or "")}: 거짓 값이면 빈 문자열. */
    public static String strOrEmpty(Object value) {
        return truthy(value) ? str(value) : "";
    }

    private static String typeName(Object v) {
        if (v instanceof Map<?, ?>) return "dict";
        if (v instanceof Collection<?>) return "list";
        return v.getClass().getSimpleName();
    }

    // ------------------------------------------------------------------ 반올림·서식
    /** Python {@code round(x, digits)} (이진 정확값 기준 HALF_EVEN). */
    public static double round(double x, int digits) {
        if (!Double.isFinite(x) || x == 0.0) return x;
        double r = new BigDecimal(x).setScale(digits, RoundingMode.HALF_EVEN).doubleValue();
        return r == 0.0 && x < 0 ? -0.0 : r;
    }

    /** Python {@code round(x)} → 정수 (HALF_EVEN). */
    public static long roundInt(double x) {
        return (long) Math.rint(x);
    }

    /** {@code format(x, "g")} (기본 정밀도 6). */
    public static String g(double x) {
        return g(x, 6);
    }

    /** {@code format(x, ".{p}g")}. */
    public static String g(double x, int p) {
        if (Double.isNaN(x)) return "nan";
        if (Double.isInfinite(x)) return x > 0 ? "inf" : "-inf";
        if (p == 0) p = 1;
        if (x == 0.0) return (1.0 / x < 0) ? "-0" : "0";
        boolean neg = x < 0;
        BigDecimal bd = new BigDecimal(Math.abs(x)).round(new MathContext(p, RoundingMode.HALF_EVEN));
        int exp = bd.precision() - bd.scale() - 1;
        String out;
        if (exp >= -4 && exp < p) {
            out = stripZeros(bd.setScale(Math.max(0, p - 1 - exp), RoundingMode.HALF_EVEN).toPlainString());
        } else {
            out = sci(bd, p - 1, true);
        }
        return neg ? "-" + out : out;
    }

    /** {@code format(x, ".{d}f")}. */
    public static String f(double x, int d) {
        if (Double.isNaN(x)) return "nan";
        if (Double.isInfinite(x)) return x > 0 ? "inf" : "-inf";
        boolean neg = x < 0 || (x == 0.0 && 1.0 / x < 0);
        String out = new BigDecimal(Math.abs(x)).setScale(d, RoundingMode.HALF_EVEN).toPlainString();
        return neg ? "-" + out : out;
    }

    /** {@code format(x, ".{d}e")}. */
    public static String e(double x, int d) {
        if (Double.isNaN(x)) return "nan";
        if (Double.isInfinite(x)) return x > 0 ? "inf" : "-inf";
        boolean neg = x < 0 || (x == 0.0 && 1.0 / x < 0);
        String out;
        if (x == 0.0) {
            out = (d > 0 ? "0." + "0".repeat(d) : "0") + "e+00";
        } else {
            BigDecimal bd = new BigDecimal(Math.abs(x)).round(new MathContext(d + 1, RoundingMode.HALF_EVEN));
            out = sci(bd, d, false);
        }
        return neg ? "-" + out : out;
    }

    /** 정수 천 단위 쉼표 ({@code format(n, ",")}). */
    public static String comma(long n) {
        return String.format(java.util.Locale.ROOT, "%,d", n);
    }

    /** Python {@code repr(float)} (최단 왕복 자릿수, 지수 -4 미만·16 이상이면 과학 표기). */
    public static String repr(double x) {
        if (Double.isNaN(x)) return "nan";
        if (Double.isInfinite(x)) return x > 0 ? "inf" : "-inf";
        if (x == 0.0) return (1.0 / x < 0) ? "-0.0" : "0.0";
        boolean neg = x < 0;
        BigDecimal bd = new BigDecimal(Double.toString(Math.abs(x))).stripTrailingZeros();
        int exp = bd.precision() - bd.scale() - 1;
        String out;
        if (exp >= -4 && exp < 16) {
            String plain = bd.toPlainString();
            out = plain.contains(".") ? plain : plain + ".0";
        } else {
            out = sci(bd, bd.precision() - 1, true);
        }
        return neg ? "-" + out : out;
    }

    /** 유효숫자 {@code digits+1}자리로 이미 반올림된 양수를 d.ddde±XX 형태로 쓴다. */
    private static String sci(BigDecimal bd, int decimals, boolean strip) {
        String digits = bd.unscaledValue().abs().toString();
        int exp = bd.precision() - bd.scale() - 1;
        StringBuilder sb = new StringBuilder(digits);
        while (sb.length() < decimals + 1) sb.append('0');
        String mant = sb.substring(0, 1) + (decimals > 0 ? "." + sb.substring(1, decimals + 1) : "");
        if (strip) mant = stripZeros(mant);
        String es = String.valueOf(Math.abs(exp));
        if (es.length() < 2) es = "0" + es;
        return mant + "e" + (exp < 0 ? "-" : "+") + es;
    }

    private static String stripZeros(String s) {
        if (!s.contains(".")) return s;
        int end = s.length();
        while (end > 0 && s.charAt(end - 1) == '0') end--;
        if (end > 0 && s.charAt(end - 1) == '.') end--;
        return s.substring(0, end);
    }
}
