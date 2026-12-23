package kr.co.prot.api.owner;

import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.auth.Account;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.common.Paginator;
import kr.co.prot.api.common.Rules;
import kr.co.prot.api.trainer.TrainerSummaries;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\Owner\CenterHourController, MembershipProductController, PtProductController, ExerciseController 의 index (저장·수정은 PHP) */
@RestController
public class OwnerCatalogController {

    private static final List<String> WEEKDAYS = List.of("MON", "TUE", "WED", "THU", "FRI", "SAT", "SUN", "HOLIDAY");
    private static final List<String> PARTS = List.of("LOWER", "UPPER", "CHEST", "BACK", "SHOULDER", "CORE", "FULL_BODY", "CARDIO");

    private final JdbcClient jdbc;
    private final OwnerCenter ownerCenter;
    private final TrainerSummaries trainers;

    public OwnerCatalogController(JdbcClient jdbc, OwnerCenter ownerCenter, TrainerSummaries trainers) {
        this.jdbc = jdbc;
        this.ownerCenter = ownerCenter;
        this.trainers = trainers;
    }

    @GetMapping("/api/owner/center-hours")
    Map<String, Object> hours(@RequestParam Map<String, String> params, HttpServletRequest request) {
        Rules rules = new Rules(params, Map.of("type", "유형")).required("type").in("type", List.of("OPERATION", "CONSULTATION"));
        rules.validate();
        long centerId = ownerCenter.currentOrFail(CurrentAccount.get().orElseThrow(), request.getHeader("X-Center-Id"));
        return Map.of("data", hourItems(centerId, rules.get("type")));
    }

    private List<Map<String, Object>> hourItems(long centerId, String type) {
        List<Map<String, Object>> rows = jdbc.sql("select * from center_hours where center_id = :c and type = :t order by id")
                .param("c", centerId).param("t", type).query().listOfRows();
        rows.sort((a, b) -> Integer.compare(WEEKDAYS.indexOf((String) a.get("day")), WEEKDAYS.indexOf((String) b.get("day"))));
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", ((Number) r.get("id")).longValue());
            m.put("type", r.get("type"));
            m.put("day", r.get("day"));
            m.put("start_time", r.get("start_time"));
            m.put("end_time", r.get("end_time"));
            m.put("is_closed", asInt(r.get("is_closed")));
            items.add(m);
        }
        return items;
    }

    private static final Map<String, String> DAY_LABEL = Map.of("MON", "월요일", "TUE", "화요일", "WED", "수요일", "THU", "목요일", "FRI", "금요일", "SAT", "토요일", "SUN", "일요일", "HOLIDAY", "공휴일");
    private static final java.util.regex.Pattern START = java.util.regex.Pattern.compile("^([01]\\d|2[0-3]):[0-5]\\d$");
    private static final java.util.regex.Pattern END = java.util.regex.Pattern.compile("^(?!00:00$)(([01]\\d|2[0-3]):[0-5]\\d|24:00)$");

    /** PHP Owner\CenterHourController::update — 8줄을 한 번에 저장한다 */
    @org.springframework.web.bind.annotation.PatchMapping("/api/owner/center-hours")
    Map<String, Object> updateHours(@org.springframework.web.bind.annotation.RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        Map<String, Object> in = body == null ? Map.of() : body;
        Rules rules = Rules.ofBody(in, Map.of("type", "유형")).required("type").in("type", List.of("OPERATION", "CONSULTATION"));
        Object hoursRaw = in.get("hours");
        boolean isList = hoursRaw instanceof List<?>;
        if (hoursRaw == null || (hoursRaw instanceof String str && str.isBlank())) {
            rules.addError("hours", "hours", ":attribute(을)를 입력해주세요.");
        } else {
            if (!isList) {
                rules.addErrorAlso("hours", "hours", ":attribute(은)는 배열이어야 합니다.");
            }
            if (!isList || ((List<?>) hoursRaw).size() != 8) {
                rules.addErrorAlso("hours", "hours", ":attribute(은)는 8개여야 합니다.");
            }
        }
        List<Map<String, Object>> hours = new ArrayList<>();
        if (isList) {
            for (Object o : (List<?>) hoursRaw) {
                Map<String, Object> m = new LinkedHashMap<>();
                if (o instanceof Map<?, ?> om) {
                    om.forEach((k, v) -> m.put(String.valueOf(k), v));
                }
                hours.add(m);
            }
            for (String field : List.of("day", "start_time", "end_time", "is_closed")) {
                for (int i = 0; i < hours.size(); i++) {
                    String key = "hours." + i + "." + field;
                    Object v = hours.get(i).get(field);
                    boolean blank = v == null || (v instanceof String sv && sv.isBlank());
                    if (blank) {
                        rules.addErrorAlso(key, key, ":attribute(을)를 입력해주세요.");
                        continue;
                    }
                    if ("is_closed".equals(field)) {
                        boolean okBool = v instanceof Boolean || (v instanceof Number n && (n.intValue() == 0 || n.intValue() == 1) && n.doubleValue() == n.intValue()) || "0".equals(v) || "1".equals(v);
                        if (!okBool) {
                            rules.addErrorAlso(key, key, ":attribute(은)는 참 또는 거짓이어야 합니다.");
                        }
                        continue;
                    }
                    boolean isString = v instanceof String;
                    if (!isString) {
                        rules.addErrorAlso(key, key, ":attribute(은)는 문자열이어야 합니다.");
                    }
                    String text = String.valueOf(v);
                    if ("day".equals(field)) {
                        if (!DAY_LABEL.containsKey(text)) {
                            rules.addErrorAlso(key, key, "선택한 :attribute(이)가 올바르지 않습니다.");
                        }
                        final String dayText = text;
                        long same = hours.stream().filter(h -> h.get("day") != null && String.valueOf(h.get("day")).equals(dayText)).count();
                        if (same > 1) {
                            rules.addErrorAlso(key, key, ":attribute에 중복된 값이 있습니다.");
                        }
                    } else if (!("start_time".equals(field) ? START : END).matcher(text).matches()) {
                        rules.addErrorAlso(key, key, ":attribute 형식이 올바르지 않습니다.");
                    }
                }
            }
        }
        rules.validate();

        long centerId = ownerCenter.currentOrFail(CurrentAccount.get().orElseThrow(), request.getHeader("X-Center-Id"));
        for (Map<String, Object> h : hours) {
            if (!closed(h) && ((String) h.get("start_time")).compareTo((String) h.get("end_time")) >= 0) {
                throw new kr.co.prot.api.common.FailedException(DAY_LABEL.get((String) h.get("day")) + " 시작 시간은 끝 시간보다 빨라야 합니다.");
            }
        }
        String type = rules.get("type");
        java.time.LocalDateTime now = java.time.LocalDateTime.now(kr.co.prot.api.common.Dates.SEOUL);
        for (Map<String, Object> h : hours) {
            Object existing = jdbc.sql("select id from center_hours where center_id = :c and type = :t and day = :d").param("c", centerId).param("t", type).param("d", h.get("day")).query(Long.class).optional().orElse(null);
            int isClosed = closed(h) ? 1 : 0;
            if (existing == null) {
                jdbc.sql("insert into center_hours (center_id, type, day, start_time, end_time, is_closed, created_at, updated_at) values (:c, :t, :d, :s, :e, :x, :now, :now)")
                        .param("c", centerId).param("t", type).param("d", h.get("day")).param("s", h.get("start_time")).param("e", h.get("end_time")).param("x", isClosed).param("now", now).update();
            } else {
                jdbc.sql("update center_hours set updated_at = if(start_time <=> :s and end_time <=> :e and is_closed <=> :x, updated_at, :now), start_time = :s, end_time = :e, is_closed = :x where id = :id")
                        .param("s", h.get("start_time")).param("e", h.get("end_time")).param("x", isClosed).param("now", now).param("id", existing).update();
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", true);
        out.put("data", hourItems(centerId, type));
        out.put("message", "성공적으로 처리되었습니다.");
        return out;
    }

    private static boolean closed(Map<String, Object> h) {
        Object v = h.get("is_closed");
        return Boolean.TRUE.equals(v) || "1".equals(String.valueOf(v)) || (v instanceof Number n && n.intValue() == 1);
    }

    @GetMapping("/api/owner/membership-products")
    Map<String, Object> membershipProducts(HttpServletRequest request) {
        long centerId = ownerCenter.currentOrFail(CurrentAccount.get().orElseThrow(), request.getHeader("X-Center-Id"));
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : jdbc.sql("select * from membership_products where center_id = :c and deleted_at is null order by `order`, id").param("c", centerId).query().listOfRows()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", ((Number) r.get("id")).longValue());
            m.put("name", r.get("name"));
            m.put("months", ((Number) r.get("months")).intValue());
            m.put("price", ((Number) r.get("price")).longValue());
            m.put("is_visible", asInt(r.get("is_visible")));
            m.put("order", ((Number) r.get("order")).longValue());
            items.add(m);
        }
        return Map.of("data", items);
    }

    @GetMapping("/api/owner/pt-products")
    Map<String, Object> ptProducts(HttpServletRequest request) {
        long centerId = ownerCenter.currentOrFail(CurrentAccount.get().orElseThrow(), request.getHeader("X-Center-Id"));
        List<Map<String, Object>> rows = jdbc.sql("select * from pt_products where center_id = :c and deleted_at is null order by `order`, id").param("c", centerId).query().listOfRows();
        Map<Long, Map<String, Object>> trainerById = trainers.byIds(rows.stream().map(r -> ((Number) r.get("trainer_id")).longValue()).distinct().toList());
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            long price = ((Number) r.get("price")).longValue();
            long count = ((Number) r.get("lesson_count")).longValue();
            long trainerId = ((Number) r.get("trainer_id")).longValue();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", ((Number) r.get("id")).longValue());
            m.put("trainer_id", trainerId);
            m.put("type", r.get("type"));
            m.put("name", r.get("name"));
            m.put("subtitle", r.get("subtitle"));
            m.put("lesson_count", count);
            m.put("lesson_minutes", ((Number) r.get("lesson_minutes")).longValue());
            m.put("price", price);
            m.put("valid_months", ((Number) r.get("valid_months")).longValue());
            m.put("is_visible", asInt(r.get("is_visible")));
            m.put("order", ((Number) r.get("order")).longValue());
            m.put("price_per_lesson", price / count);
            Map<String, Object> t = trainerById.get(trainerId);
            if (t != null) {
                Map<String, Object> withContact = new LinkedHashMap<>();
                for (Map.Entry<String, Object> e : t.entrySet()) {
                    withContact.put(e.getKey(), e.getValue());
                    if ("name".equals(e.getKey())) {
                        withContact.put("contact", jdbc.sql("select contact from trainers where id = :id").param("id", trainerId).query(String.class).single());
                    }
                }
                t = withContact;
            }
            m.put("trainer", t);
            items.add(m);
        }
        return Map.of("data", items);
    }

    @GetMapping("/api/owner/exercises")
    Map<String, Object> exercises(@RequestParam Map<String, String> params, HttpServletRequest request) {
        Rules rules = new Rules(params, Map.of("per_page", "페이지 크기")).in("ownership", List.of("owned", "not_owned")).in("part", PARTS).string("word", 500)
                .integerBetween("page", 1, Integer.MAX_VALUE).integerBetween("per_page", 1, Integer.MAX_VALUE);
        rules.validate();
        long centerId = ownerCenter.currentOrFail(CurrentAccount.get().orElseThrow(), request.getHeader("X-Center-Id"));
        String search = " from exercises e where e.deleted_at is null";
        Map<String, Object> bind = new HashMap<>();
        bind.put("c", centerId);
        if (rules.filled("part")) {
            search += " and e.part = :part";
            bind.put("part", rules.get("part"));
        }
        if (rules.filled("word")) {
            search += " and (e.name like :w or e.equipment like :w)";
            bind.put("w", "%" + rules.get("word") + "%");
        }
        String owned = " and exists (select 1 from center_exercises ce where ce.exercise_id = e.id and ce.center_id = :c)";
        String where = search + ("owned".equals(rules.get("ownership")) ? owned : "not_owned".equals(rules.get("ownership")) ? " and not exists (select 1 from center_exercises ce where ce.exercise_id = e.id and ce.center_id = :c)" : "");
        int perPage = rules.filled("per_page") ? Integer.parseInt(rules.get("per_page")) : 10;
        int page = Paginator.pageOf(params.get("page"));
        long total = jdbc.sql("select count(*)" + where).params(bind).query(Long.class).single();
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : jdbc.sql("select e.*, exists (select 1 from center_exercises ce where ce.exercise_id = e.id and ce.center_id = :c) as is_owned" + where + " order by e.`order`, e.id limit :limit offset :offset")
                .params(bind).param("limit", perPage).param("offset", (long) (page - 1) * perPage).query().listOfRows()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", ((Number) r.get("id")).longValue());
            m.put("name", r.get("name"));
            m.put("equipment", r.get("equipment"));
            m.put("part", r.get("part"));
            m.put("order", ((Number) r.get("order")).longValue());
            m.put("is_owned", asInt(r.get("is_owned")));
            items.add(m);
        }
        Map<String, Object> body = Paginator.of(items, total, page, perPage, request.getRequestURL().toString());
        Map<String, Object> counts = new LinkedHashMap<>();
        counts.put("total", jdbc.sql("select count(*)" + search).params(bind).query(Long.class).single());
        counts.put("owned", jdbc.sql("select count(*)" + search + owned).params(bind).query(Long.class).single());
        body.put("counts", counts);
        return body;
    }

    private static int asInt(Object v) {
        return v instanceof Boolean b ? (b ? 1 : 0) : ((Number) v).intValue();
    }
}
