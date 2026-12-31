package kr.co.prot.api.common;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Laravel 검증 규칙의 필요한 부분만 옮긴 검증기. 필드마다 처음 실패한 규칙 하나만 메시지로 낸다 (Laravel 과 같음).
 * 문구는 PHP resources/lang/ko/validation.php 와 같게 맞춘다.
 */
public final class Rules {

    // PHP is_numeric
    private static final Pattern NUMERIC = Pattern.compile("^\\s*[+-]?(\\d+(\\.\\d*)?|\\.\\d+)([eE][+-]?\\d+)?\\s*$");
    private static final Pattern INTEGER = Pattern.compile("^[+-]?\\d+$");

    // PHP TrimStrings 의 except 와 같다 (description 은 우리 앱이 추가한 것)
    private static final java.util.Set<String> NO_TRIM = java.util.Set.of("current_password", "password", "password_confirmation", "description");

    /** Laravel Str::trim — 앞뒤의 유니코드 공백(NBSP, 전각 공백 포함)과 보이지 않는 글자를 지운다 */
    public static String phpTrim(String v) {
        int a = 0, b = v.length();
        while (a < b && invisible(v.codePointAt(a))) {
            a += Character.charCount(v.codePointAt(a));
        }
        while (b > a && invisible(v.codePointBefore(b))) {
            b -= Character.charCount(v.codePointBefore(b));
        }
        return v.substring(a, b);
    }

    // PCRE \s(유니코드 공백) + " \n\r\t\v\0" + Str::INVISIBLE_CHARACTERS (Laravel Str.php 의 목록 그대로)
    private static final java.util.Set<Integer> INVISIBLE = java.util.Set.of(
            0x0, 0x9, 0xA, 0xB, 0xC, 0xD, 0x20, 0x85, 0xA0, 0xAD, 0x34F, 0x61C, 0x115F, 0x1160, 0x1680, 0x17B4, 0x17B5, 0x180E, 0x2000, 0x2001, 0x2002, 0x2003, 0x2004, 0x2005, 0x2006, 0x2007, 0x2008, 0x2009, 0x200A, 0x200B, 0x200C, 0x200D, 0x200E, 0x200F, 0x2028, 0x2029, 0x202F, 0x205F, 0x2060, 0x2061, 0x2062, 0x2063, 0x2064, 0x2065, 0x206A, 0x206B, 0x206C, 0x206D, 0x206E, 0x206F, 0x2800, 0x3000, 0x3164, 0xFEFF, 0xFFA0, 0x1D159, 0x1D173, 0x1D174, 0x1D175, 0x1D176, 0x1D177, 0x1D178, 0x1D179, 0x1D17A, 0xE0020);

    private static boolean invisible(int c) {
        return INVISIBLE.contains(c);
    }

    private final Map<String, String> params;
    private final Map<String, String> attributes;
    private final Map<String, List<String>> errors = new LinkedHashMap<>();
    // 오류를 담는 칸(필드)의 수 한도. 배열 항목마다 오류를 만드는 검사에 수십만 개짜리 배열이 오면 오류 메시지와 응답이 메모리를 다 먹는다.
    // 한도를 넘는 칸의 오류는 담지 않고 개수만 센다 (응답의 "(외 N건)" 에는 들어간다). 이 한도 안이면 PHP 응답과 한 글자도 다르지 않다
    static final int MAX_ERROR_FIELDS = 200;
    private int dropped;
    // JSON 숫자로 온 값. PHP 는 정수 20261230 을 문자열 "20261230" 과 다르게 읽으므로 숫자 해석(phpDate)을 쓰지 않는다
    private final java.util.Set<String> numberRaw = new java.util.HashSet<>();

    /** params: 요청 값. 공백뿐인 값은 null 로 본다 (Laravel TrimStrings + ConvertEmptyStringsToNull) */
    public Rules(Map<String, String> params, Map<String, String> attributes) {
        this.params = new LinkedHashMap<>();
        params.forEach((k, v) -> {
            String t = v == null || NO_TRIM.contains(k) ? v : phpTrim(v);
            this.params.put(k, t == null || t.isEmpty() ? null : t);
        });
        this.attributes = attributes;
    }

    /** JSON 본문의 값(글자, 숫자, 참거짓)을 폼 값처럼 글자로 바꿔 만든다. 참거짓은 "1"/"0" */
    public static Rules ofBody(Map<String, Object> body, Map<String, String> attributes) {
        Map<String, String> params = new java.util.HashMap<>();
        if (body != null) {
            body.forEach((k, v) -> {
                if (v instanceof Boolean b) {
                    params.put(k, b ? "1" : "0");
                } else if (v != null) {
                    params.put(k, v.toString());
                }
            });
        }
        Rules rules = new Rules(params, attributes);
        if (body != null) {
            body.forEach((k, v) -> {
                if (v instanceof Number) {
                    rules.numberRaw.add(k);
                }
            });
        }
        return rules;
    }

    public String get(String field) {
        return params.get(field);
    }

    public boolean filled(String field) {
        return params.get(field) != null;
    }

    public String name(String field) {
        String given = attributes.get(field);
        return isDefaultName(field, given) ? FieldNames.of(field) : given;
    }

    /** 코드가 직접 적은 이름이 PHP 기본(필드명의 밑줄을 공백으로 바꾼 것)이면 이 요청의 이름, 없으면 PHP 가 쓰는 한국어 이름(FieldNames)으로 바꾼다. 따로 적은 이름은 그대로 쓴다 */
    private String shown(String field, String given) {
        return isDefaultName(field, given) ? name(field) : given;
    }

    private static boolean isDefaultName(String field, String name) {
        return name == null || name.equals(field) || name.equals(field.replace('_', ' '));
    }

    // 한도를 넘는 새 칸이면 담지 않고 센다 (메시지를 만들기 전에 불러, 큰 배열에서 글자 만들기도 건너뛴다)
    private boolean full(String field) {
        if (errors.size() >= MAX_ERROR_FIELDS && !errors.containsKey(field)) {
            dropped++;
            return true;
        }
        return false;
    }

    private void fail(String field, String message) {
        if (!full(field)) {
            errors.computeIfAbsent(field, k -> new ArrayList<>()).add(Josa.resolve(message.replace(":attribute", name(field))));
        }
    }

    /** 항목 이름을 따로 주는 오류 (배열 항목 specialties.0 처럼 필드가 params 에 없는 경우) */
    public Rules addError(String field, String attributeName, String message) {
        if (!failed(field) && !full(field)) {
            errors.computeIfAbsent(field, k -> new ArrayList<>()).add(Josa.resolve(message.replace(":attribute", shown(field, attributeName))));
        }
        return this;
    }

    /** 같은 항목에 오류가 이미 있어도 덧붙인다 (규칙마다 따로 실패하는 경우) */
    public Rules addErrorAlso(String field, String attributeName, String message) {
        if (!full(field)) {
            errors.computeIfAbsent(field, k -> new ArrayList<>()).add(Josa.resolve(message.replace(":attribute", shown(field, attributeName))));
        }
        return this;
    }

    /** integer + between:min,max 규칙 (범위 밖이면 "min에서 max 사이" 문구) */
    private static Long toLong(String v) {
        try {
            return Long.parseLong(v.replaceFirst("^\\+", ""));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    public Rules integerWithin(String field, int min, int max) {
        String v = params.get(field);
        if (v == null || failed(field)) {
            return this;
        }
        if (!INTEGER.matcher(v).matches()) {
            fail(field, ":attribute(은)는 정수여야 합니다.");
            return this;
        }
        Long parsed = toLong(v);
        if (parsed == null) {   // PHP 의 정수 검사(FILTER_VALIDATE_INT)는 64비트를 넘으면 정수가 아니라고 본다
            fail(field, ":attribute(은)는 정수여야 합니다.");
            return this;
        }
        long n = parsed;
        if (n < min || n > max) {
            fail(field, ":attribute(은)는 " + min + "에서 " + max + " 사이여야 합니다.");
        }
        return this;
    }

    /** gt:other — 숫자 필드가 다른 필드보다 커야 한다 (둘 다 정수일 때만 본다) */
    public Rules greaterThan(String field, String other) {
        String v = params.get(field);
        String o = params.get(other);
        if (v == null || failed(field) || !INTEGER.matcher(v).matches()) {
            return this;
        }
        if (o == null || !INTEGER.matcher(o).matches()) {
            // 비교할 값이 없거나 숫자가 아니면 통과하지 못한다 (:value 는 다른 필드의 이름)
            fail(field, ":attribute(은)는 " + name(other) + "보다 커야 합니다.");
            return this;
        }
        Long vl = toLong(v), ol = toLong(o);
        if (vl != null && ol != null && vl <= ol) {
            fail(field, ":attribute(은)는 " + o.replaceFirst("^\\+", "") + "보다 커야 합니다.");
        }
        return this;
    }

    /** 다른 검사에서 난 오류를 이어 붙인다 (중첩 항목을 따로 검사할 때) */
    public Rules merge(Rules other) {
        other.errors.forEach((k, v) -> {
            if (errors.size() >= MAX_ERROR_FIELDS && !errors.containsKey(k)) {
                dropped += v.size();
            } else {
                errors.computeIfAbsent(k, x -> new ArrayList<>()).addAll(v);
            }
        });
        dropped += other.dropped;
        return this;
    }

    public Rules dropErrors(String field) {
        errors.remove(field);
        return this;
    }

    public boolean hasError(String field) {
        return errors.containsKey(field);
    }

    private boolean failed(String field) {
        return errors.containsKey(field);
    }

    public Rules string(String field, int max) {
        String v = params.get(field);
        if (v == null || failed(field)) {
            return this;
        }
        if (v.codePointCount(0, v.length()) > max) {
            fail(field, ":attribute(은)는 " + max + "자를 초과할 수 없습니다.");
        }
        return this;
    }

    // 줄바꿈, 제어 문자, 글 방향을 바꾸는 문자 (PHP UserRequest 의 not_regex 와 같다)
    private static final Pattern CONTROL = Pattern.compile("[\\p{Cc}\\p{Zl}\\p{Zp}\\x{202A}-\\x{202E}\\x{2066}-\\x{2069}]");

    public Rules noControlChars(String field) {
        String v = params.get(field);
        if (v != null && !failed(field) && CONTROL.matcher(v).find()) {
            fail(field, ":attribute 형식이 올바르지 않습니다.");
        }
        return this;
    }

    public Rules numericBetween(String field, double min, double max, String minText, String maxText) {
        String v = params.get(field);
        if (v == null || failed(field)) {
            return this;
        }
        if (!NUMERIC.matcher(v).matches()) {
            fail(field, ":attribute(은)는 숫자여야 합니다.");
            return this;
        }
        double d = Double.parseDouble(v.trim());
        if (d < min || d > max) {
            fail(field, ":attribute(은)는 " + minText + "에서 " + maxText + " 사이여야 합니다.");
        }
        return this;
    }

    public Rules requiredWith(String field, String other) {
        if (params.get(field) == null && params.get(other) != null && !failed(field)) {
            fail(field, name(other) + "(이)가 있을 때 :attribute(을)를 입력해주세요.");
        }
        return this;
    }

    public Rules requiredWithout(String field, String other) {
        if (params.get(field) == null && params.get(other) == null && !failed(field)) {
            fail(field, name(other) + "(이)가 없을 때 :attribute(을)를 입력해주세요.");
        }
        return this;
    }

    public Rules integerBetween(String field, long min, long max) {
        String v = params.get(field);
        if (v == null || failed(field)) {
            return this;
        }
        if (!INTEGER.matcher(v).matches()) {
            fail(field, ":attribute(은)는 정수여야 합니다.");
            return this;
        }
        Long parsed = toLong(v);
        if (parsed == null) {   // PHP 의 정수 검사(FILTER_VALIDATE_INT)는 64비트를 넘으면 정수가 아니라고 본다
            fail(field, ":attribute(은)는 정수여야 합니다.");
            return this;
        }
        long n = parsed;
        if (n < min) {
            fail(field, ":attribute(은)는 최소 " + min + " 이상이어야 합니다.");
        } else if (n > max) {
            fail(field, ":attribute(은)는 " + max + " 이하여야 합니다.");
        }
        return this;
    }

    public Rules bool(String field) {
        String v = params.get(field);
        if (v == null || failed(field)) {
            return this;
        }
        if (!List.of("1", "0").contains(v)) {
            fail(field, ":attribute(은)는 참 또는 거짓이어야 합니다.");
        }
        return this;
    }

    /** date_format:Y-m-d — 실제 있는 날짜여야 한다. PHP 의 Y 는 4자리라 +12345-01-01 같은 연도는 받지 않는다 (DB 날짜 범위를 넘어 저장에서 500 이 난다) */
    public Rules dateYmd(String field) {
        String v = params.get(field);
        if (v == null || failed(field)) {
            return this;
        }
        try {
            if (!v.matches("\\d{4}-\\d{2}-\\d{2}")) {
                throw new java.time.format.DateTimeParseException("", v, 0);
            }
            java.time.LocalDate.parse(v, java.time.format.DateTimeFormatter.ofPattern("uuuu-MM-dd").withResolverStyle(java.time.format.ResolverStyle.STRICT));
        } catch (java.time.format.DateTimeParseException e) {
            fail(field, ":attribute(은)는 Y-m-d 형식과 일치하지 않습니다.");
        }
        return this;
    }

    /** date — strtotime 으로 읽히는 날짜 (여기서는 Y-m-d 와 시각이 붙은 형식만 받는다) */
    public Rules date(String field) {
        String v = params.get(field);
        if (v == null || failed(field)) {
            return this;
        }
        if (parseDate(v) == null) {
            fail(field, ":attribute(은)는 유효한 날짜가 아닙니다.");
        }
        return this;
    }

    /** after_or_equal:other — 다른 필드의 날짜와 같거나 뒤여야 한다 (다른 필드가 날짜가 아니면 통과하지 못한다) */
    public Rules afterOrEqual(String field, String other) {
        String v = params.get(field);
        if (v == null || failed(field)) {
            return this;
        }
        if (params.get(other) == null) {
            return this; // 비교할 값이 없으면 보지 않는다
        }
        java.time.LocalDate a = phpDateOf(field);
        java.time.LocalDate b = phpDateOf(other);
        if (a == null || b == null || a.isBefore(b)) {
            fail(field, ":attribute(은)는 " + name(other) + "보다 이후거나 같아야 합니다.");
        }
        return this;
    }

    /** after_or_equal:today — 형식이 틀려도 따로 검사한다 (Laravel 은 bail 이 없으면 모든 규칙을 본다) */
    public Rules afterOrEqualToday(String field, java.time.LocalDate today) {
        String v = params.get(field);
        if (v == null) {
            return this;
        }
        String slashFixed = v.replaceFirst("^(\\d{4})/(\\d{1,2})/(\\d{1,2})$", "$1-$2-$3");
        java.time.LocalDate a = numberRaw.contains(field) ? parseDate(slashFixed) : phpDate(slashFixed);
        if (a == null) {
            // strtotime 은 2월 30일을 3월 2일로 넘겨 읽는다
            java.util.regex.Matcher m = Pattern.compile("^(\\d{4})-(\\d{1,2})-(\\d{1,2})$").matcher(v);
            if (m.matches() && Integer.parseInt(m.group(2)) >= 1 && Integer.parseInt(m.group(2)) <= 12 && Integer.parseInt(m.group(3)) >= 1) {
                a = java.time.LocalDate.of(Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)), 1).plusDays(Integer.parseInt(m.group(3)) - 1L);
            }
        }
        if (a == null || a.isBefore(today)) {
            fail(field, ":attribute(은)는 today보다 이후거나 같아야 합니다.");
        }
        return this;
    }

    /** strtotime 이 읽는 날짜 (Y-m-d 와 숫자만 있는 20261230, 1500 같은 문자열). 읽지 못하면 null */
    public static java.time.LocalDate phpDate(String v) {
        if (v == null) {
            return null;
        }
        return v.matches("\\d+") ? parseDigits(v) : parseDate(v);
    }

    /** 필드 값을 strtotime 처럼 읽는다. 숫자만 있는 문자열(20261230)은 문자열로 왔을 때만 날짜로 읽는다 (JSON 숫자는 읽지 못한 것으로 본다) */
    public java.time.LocalDate phpDateOf(String field) {
        String v = params.get(field);
        if (v == null) {
            return null;
        }
        return numberRaw.contains(field) ? parseDate(v) : phpDate(v);
    }

    /**
     * PHP strtotime 은 숫자만 있는 문자열도 읽는다 (JSON 숫자도 문자열로 바뀌어 같다): 8자리 YYYYMMDD 와 14자리 YYYYMMDDHHmmss 는 날짜(없는 날은 다음 달로 넘김),
     * 4자리 HHmm·6자리 HHmmss 는 오늘의 시각(24시는 내일), 시가 24보다 큰 4자리는 연도. 그 밖 자릿수(1~3, 5, 7)는 읽지 못한다.
     */
    private static java.time.LocalDate parseDigits(String v) {
        java.time.LocalDate today = java.time.LocalDate.now(Dates.SEOUL);
        int n = v.length();
        if (n == 4 || n == 6) {
            int h = Integer.parseInt(v.substring(0, 2));
            if (n == 4 && h > 24) {
                return today.withYear(Integer.parseInt(v));
            }
            int mi = Integer.parseInt(v.substring(2, 4));
            int sec = n == 6 ? Integer.parseInt(v.substring(4, 6)) : 0;
            return h > 24 || mi > 59 || sec > 59 ? null : (h == 24 ? today.plusDays(1) : today);
        }
        if (n == 8 || n == 14) {
            int y = Integer.parseInt(v.substring(0, 4)), mo = Integer.parseInt(v.substring(4, 6)), d = Integer.parseInt(v.substring(6, 8));
            if (mo < 1 || mo > 12 || d < 1 || d > 31 || y < 1) {
                return null;
            }
            java.time.LocalDate date = java.time.LocalDate.of(y, mo, 1).plusDays(d - 1L);
            if (n == 14) {
                int h = Integer.parseInt(v.substring(8, 10)), mi = Integer.parseInt(v.substring(10, 12)), sec = Integer.parseInt(v.substring(12, 14));
                if (h > 24 || mi > 59 || sec > 59) {
                    return null;
                }
                return h == 24 ? date.plusDays(1) : date;
            }
            return date;
        }
        return null;
    }

    private static final Pattern DATE_TIME = Pattern.compile("^(\\d{4})-(\\d{1,2})-(\\d{1,2})(?:[ T](\\d{1,2}):(\\d{2})(?::(\\d{2}))?(?:\\.\\d+)?(Z|[+-]\\d{2}:?\\d{2})?)?$");

    /** strtotime 이 읽은 날짜와 시각. offsetSeconds 는 글자에 오프셋(Z, +09:00)이 있을 때만 있다 */
    public record DateTimeValue(java.time.LocalDateTime local, Integer offsetSeconds) {
    }

    /**
     * strtotime 이 읽는 "Y-m-d[ T]H:i[:s][.f][Z|±hh[:]mm]" (이 모양만 받는다). 읽지 못하면 null. 시각 범위는 PHP 와 같다:
     * 시 0~24 (24시는 다음 날 0시), 분 0~59, 초 0~60 (60초는 다음 분), 오프셋은 시 0~24, 분 0~59 (+24:00 은 읽히고 +25:00 은 읽히지 않는다).
     * 24:00:00 이나 23:59:60 은 시각이 넘쳐 다음 날로 읽는다 (Carbon::parse 와 같다)
     */
    public static DateTimeValue parseDateTime(String v) {
        Matcher m = DATE_TIME.matcher(v);
        if (!m.matches()) {
            return null;
        }
        try {
            java.time.LocalDate date = java.time.LocalDate.of(Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)), Integer.parseInt(m.group(3)));
            int h = m.group(4) == null ? 0 : Integer.parseInt(m.group(4));
            int mi = m.group(5) == null ? 0 : Integer.parseInt(m.group(5));
            int sec = m.group(6) == null ? 0 : Integer.parseInt(m.group(6));
            if (h > 24 || mi > 59 || sec > 60) {
                return null;
            }
            Integer offset = null;
            String z = m.group(7);
            if (z != null) {
                offset = 0;
                if (!"Z".equals(z)) {
                    int oh = Integer.parseInt(z.substring(1, 3));
                    int om = Integer.parseInt(z.substring(z.length() - 2));
                    if (oh > 24 || om > 59) {
                        return null;
                    }
                    offset = (z.charAt(0) == '-' ? -1 : 1) * (oh * 3600 + om * 60);
                }
            }
            return new DateTimeValue(date.atStartOfDay().plusHours(h).plusMinutes(mi).plusSeconds(sec), offset);
        } catch (java.time.DateTimeException e) {
            return null;
        }
    }

    private static java.time.LocalDate parseDate(String v) {
        DateTimeValue t = parseDateTime(v);
        return t == null ? null : t.local().toLocalDate();
    }

    /**
     * distinct 검사용으로 항목마다 같은 값이 몇 개인지 센다. 항목마다 목록 전체를 훑으면 항목 수의 제곱이라, 배열이 크게 오면 요청 하나가 CPU 를 오래 쓴다.
     * key 는 같은 값으로 볼 기준이고 null 항목은 세지 않는다
     */
    public static <T> java.util.Map<Object, Integer> counts(java.util.Collection<T> items, java.util.function.Function<? super T, ?> key) {
        java.util.Map<Object, Integer> counts = new java.util.HashMap<>();
        for (T item : items) {
            if (item != null) {
                counts.merge(key.apply(item), 1, Integer::sum);
            }
        }
        return counts;
    }

    /** date_format:Y-m (연도는 4자리) */
    public Rules dateYm(String field) {
        String v = params.get(field);
        if (v == null || failed(field)) {
            return this;
        }
        try {
            if (!v.matches("\\d{4}-\\d{2}")) {
                throw new java.time.format.DateTimeParseException("", v, 0);
            }
            java.time.YearMonth.parse(v, java.time.format.DateTimeFormatter.ofPattern("uuuu-MM").withResolverStyle(java.time.format.ResolverStyle.STRICT));
        } catch (java.time.format.DateTimeParseException e) {
            fail(field, ":attribute(은)는 Y-m 형식과 일치하지 않습니다.");
        }
        return this;
    }

    /** PtBookingRequest::productOrTicketRules — pt_product_id, pt_ticket_id 중 하나만, 정수로 */
    public Rules productOrTicket() {
        integerOnly("pt_product_id");
        integerOnly("pt_ticket_id");
        boolean hasProduct = params.get("pt_product_id") != null;
        boolean hasTicket = params.get("pt_ticket_id") != null;
        if (!hasProduct && !hasTicket) {
            fail("pt_product_id", ":values(이)가 없을 때 :attribute(을)를 입력해주세요.".replace(":values", name("pt_ticket_id")));
            fail("pt_ticket_id", ":values(이)가 없을 때 :attribute(을)를 입력해주세요.".replace(":values", name("pt_product_id")));
        } else if (hasProduct && hasTicket && !failed("pt_product_id")) {
            fail("pt_product_id", ":attribute(이)가 있으면 :other(을)를 입력할 수 없습니다.".replace(":other", name("pt_ticket_id")));
        }
        return this;
    }

    private void integerOnly(String field) {
        String v = params.get(field);
        if (v != null && (!INTEGER.matcher(v).matches() || toLong(v) == null)) {
            fail(field, ":attribute(은)는 정수여야 합니다.");
        }
    }

    public Rules required(String field) {
        // 다듬지 않는 칸(description, 비밀번호)은 공백뿐이어도 required 가 실패한다 (Laravel validateRequired: trim($value) === '')
        String v = params.get(field);
        if (v == null || v.chars().allMatch(c -> c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == 0 || c == 0x0B)) {
            fail(field, ":attribute(을)를 입력해주세요.");
        }
        return this;
    }

    /** uuid — 8-4-4-4-12 자리 16진수 (대소문자 모두) */
    public Rules uuid(String field) {
        String v = params.get(field);
        if (v != null && !failed(field) && !v.matches("(?i)[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")) {
            fail(field, ":attribute(은)는 유효한 UUID여야 합니다.");
        }
        return this;
    }

    public Rules in(String field, List<String> values) {
        String v = params.get(field);
        if (v == null || failed(field)) {
            return this;
        }
        if (!values.contains(v)) {
            fail(field, "선택한 :attribute(이)가 올바르지 않습니다.");
        }
        return this;
    }

    /** in 규칙이 앞 규칙(integer 등)에 실패했어도 따로 검사한다 (Laravel 은 bail 이 없으면 모든 규칙을 본다) */
    public Rules inAlso(String field, List<String> values) {
        String v = params.get(field);
        if (v != null && !values.contains(v)) {
            fail(field, "선택한 :attribute(이)가 올바르지 않습니다.");
        }
        return this;
    }

    public boolean isTrue(String field) {
        String v = params.get(field);
        return "true".equals(v) || "1".equals(v);
    }

    public Double decimal(String field) {
        String v = params.get(field);
        return v == null ? null : Double.parseDouble(v);
    }

    public void validate() {
        if (!errors.isEmpty()) {
            throw new ValidationFailedException(errors, dropped);
        }
    }
}
