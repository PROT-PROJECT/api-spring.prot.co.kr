package kr.co.prot.api.trainerapp;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.Rules;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.json.JsonMapper;

/** 트레이너 프로필 저장(트레이너 본인, 관리자)이 같이 쓰는 검증과 쓰기 */
public final class TrainerProfileSupport {

    public static final List<String> SPECIALTIES = List.of("CROSSFIT", "BODY_PROFILE", "DIET", "REHAB", "STRETCHING_YOGA");
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private TrainerProfileSupport() {
    }

    /** nullable string max:N. 글이 아닌 값(숫자, 배열)은 문자열 오류다 */
    public static void textRule(Rules r, Map<String, Object> in, String field, int max) {
        Object v = in.get(field);
        if (v != null && !(v instanceof String)) {
            r.addErrorAlso(field, r.name(field), ":attribute(은)는 문자열이어야 합니다.");
        } else {
            r.string(field, max);
        }
    }

    /** specialties: nullable array. 항목은 required, 전문분야 중 하나, distinct (항목 이름은 specialties.0 처럼 Laravel 이 그대로 쓴다) */
    @SuppressWarnings("unchecked")
    public static void specialtiesRules(Rules r, Object specialties) {
        if (specialties == null) {
            return;
        }
        if (!(specialties instanceof List || specialties instanceof Map)) {
            r.addError("specialties", "specialties", ":attribute(은)는 배열이어야 합니다.");
            return;
        }
        List<Object> items = new ArrayList<>(specialties instanceof List<?> l ? (List<Object>) l : ((Map<String, Object>) specialties).values());
        List<String> keys = specialties instanceof Map<?, ?> m ? new ArrayList<>(((Map<String, Object>) m).keySet()) : null;
        var counts = Rules.counts(items, x -> x);
        for (int i = 0; i < items.size(); i++) {
            String k = "specialties." + (keys != null ? keys.get(i) : i);
            Object v = items.get(i);
            if (v == null) {
                r.addError(k, k, ":attribute(을)를 입력해주세요.");
                continue;
            }
            if (!(v instanceof String sv) || !SPECIALTIES.contains(sv)) {
                r.addError(k, k, "선택한 :attribute(이)가 올바르지 않습니다.");
            }
            if (counts.get(v) > 1) {
                r.addErrorAlso(k, k, ":attribute에 중복된 값이 있습니다.");
            }
        }
    }

    private static final java.util.regex.Pattern NUMERIC = java.util.regex.Pattern.compile("[+-]?(\\d+(\\.\\d*)?|\\.\\d+)([eE][+-]?\\d+)?");

    /**
     * 연도 칸의 integer, digits:4, max(min 이 있으면 between) 규칙. Laravel 은 규칙마다 따로 검사해 실패한 규칙의 문구를 모두 낸다.
     * 숫자로 읽히지 않는 글은 크기를 글자 수로 잰다 (getSize). 값이 없으면 required 는 부르는 쪽이 본다
     */
    public static void yearRules(Rules r, String field, String label, Object value, Long min, long max) {
        if (value == null) {
            return;
        }
        String s = String.valueOf(value);
        boolean integer = !(value instanceof Boolean || value instanceof List || value instanceof Map) && s.matches("[+-]?\\d+") && fitsLong(s);
        if (!integer) {
            r.addErrorAlso(field, label, ":attribute(은)는 정수여야 합니다.");
        }
        if (!s.matches("\\d{4}")) {
            r.addErrorAlso(field, label, ":attribute(은)는 4자리 숫자여야 합니다.");
        }
        double size = NUMERIC.matcher(s).matches() ? Double.parseDouble(s) : s.codePointCount(0, s.length());
        if (min == null && size > max) {
            r.addErrorAlso(field, label, ":attribute(은)는 " + max + " 이하여야 합니다.");
        } else if (min != null && (size < min || size > max)) {
            r.addErrorAlso(field, label, ":attribute(은)는 " + min + "에서 " + max + " 사이여야 합니다.");
        }
    }

    private static boolean fitsLong(String s) {
        try {
            Long.parseLong(s.replaceFirst("^\\+", ""));
            return true;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    /**
     * trainerProfile->update(next): 바뀐 칸만 쓰고, 바뀐 것이 없으면 updated_at 도 건드리지 않는다 (Eloquent 의 dirty 검사).
     * specialties 값은 목록이나 맵이고, 비었으면 null 로 쓴다 (`$data['specialties'] ?: null`)
     */
    public static void update(JdbcClient jdbc, Map<String, Object> profile, Map<String, Object> next) {
        List<String> changed = new ArrayList<>();
        Map<String, Object> params = new LinkedHashMap<>();
        for (var e : next.entrySet()) {
            Object old = profile.get(e.getKey());
            Object value = e.getValue();
            boolean same;
            if ("specialties".equals(e.getKey())) {
                boolean empty = value == null || (value instanceof List<?> l && l.isEmpty()) || (value instanceof Map<?, ?> m && m.isEmpty());
                value = empty ? null : value;
                same = old == null ? value == null : value != null && JSON.readValue(String.valueOf(old), Object.class).equals(value);
                value = value == null ? null : JSON.writeValueAsString(value);
            } else if ("career_started_year".equals(e.getKey())) {
                same = old == null ? value == null : value != null && ((Number) old).longValue() == ((Number) value).longValue();
            } else {
                same = java.util.Objects.equals(old, value);
            }
            if (!same) {
                changed.add(e.getKey());
                params.put(e.getKey(), value);
            }
        }
        if (changed.isEmpty()) {
            return;
        }
        StringBuilder sql = new StringBuilder("update trainer_profiles set updated_at = :now");
        for (String c : changed) {
            sql.append(", ").append(c).append(" = :").append(c);
        }
        var q = jdbc.sql(sql.append(" where id = :id").toString()).param("now", LocalDateTime.now(Dates.SEOUL).withNano(0)).param("id", ((Number) profile.get("id")).longValue());
        for (var e : params.entrySet()) {
            q = e.getValue() == null ? q.param(e.getKey(), null, java.sql.Types.VARCHAR) : q.param(e.getKey(), e.getValue());
        }
        q.update();
    }
}
