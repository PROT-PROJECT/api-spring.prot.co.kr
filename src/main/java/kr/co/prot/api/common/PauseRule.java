package kr.co.prot.api.common;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** pause_rule json 칸 {is_allowed, count, max_days, total_days} 읽기와 PATCH 본문 검증 (PHP PauseRuleRequest) */
public final class PauseRule {
    /** PHP PauseRuleRequest 의 attributes() */
    private static final Map<String, String> NAMES = Map.of("is_allowed", "허용 여부", "count", "휴회 횟수", "max_days", "1회 최대 일수", "total_days", "누적 최대 일수");
    private static final Pattern PAIR = Pattern.compile("\"(\\w+)\"\\s*:\\s*(null|true|false|-?\\d+)");

    private PauseRule() {
    }

    /** DB 의 json 글자를 저장된 키 순서 그대로 응답 값으로 (null 이면 제한 없음) */
    public static Map<String, Object> parse(Object raw) {
        if (raw == null) {
            return null;
        }
        Map<String, Object> m = new LinkedHashMap<>();
        Matcher mt = PAIR.matcher(raw.toString());
        while (mt.find()) {
            String v = mt.group(2);
            m.put(mt.group(1), v.equals("null") ? null : v.equals("true") ? Boolean.TRUE : v.equals("false") ? Boolean.FALSE : (Object) Long.parseLong(v));
        }
        return m;
    }

    /** 본문을 검사하고 저장할 json 글자를 돌려준다. 빈 문자열은 비운 값(null)으로 본다 */
    public static String validate(Map<String, Object> body) {
        Map<String, Object> in = new LinkedHashMap<>();
        if (body != null) {
            body.forEach((k, v) -> {
                if (v instanceof String s) {
                    s = s.trim();
                    if (!s.isEmpty()) {
                        in.put(k, s);
                    }
                } else if (v != null) {
                    in.put(k, v);
                }
            });
        }
        Rules r = Rules.ofBody(in, NAMES);
        r.required("is_allowed").bool("is_allowed");
        for (String f : new String[] {"count", "max_days", "total_days"}) {
            r.integerBetween(f, 1, 999);
        }
        r.validate();
        boolean allowed = r.isTrue("is_allowed");
        StringBuilder sb = new StringBuilder("{\"is_allowed\":").append(allowed ? 1 : 0);
        for (String f : new String[] {"count", "max_days", "total_days"}) {
            sb.append(",\"").append(f).append("\":").append(allowed && r.filled(f) ? Long.parseLong(r.get(f).replaceFirst("^\\+", "")) : "null");
        }
        return sb.append("}").toString();
    }
}
