package kr.co.prot.api.admin;

import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.ModelNotFoundException;
import kr.co.prot.api.common.Paginator;
import kr.co.prot.api.common.Rules;
import kr.co.prot.api.ptbooking.PtBookingController;
import kr.co.prot.api.routine.RoutineController;
import org.springframework.jdbc.core.simple.JdbcClient;
import java.time.LocalDateTime;
import kr.co.prot.api.common.FailedException;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\\Admin\\RoutineController, PtBookingController, ConsultationController 의 index, show */
@RestController
public class AdminActivityController {

    private static final Map<String, String> ATTRS = Map.ofEntries(
            Map.entry("per_page", "페이지 크기"), Map.entry("word", "검색어"), Map.entry("status", "상태"), Map.entry("started_at", "시작일"), Map.entry("ended_at", "종료일"),
            Map.entry("order_by", "정렬 기준"), Map.entry("order_direction", "정렬 방향"), Map.entry("is_draft", "is draft"), Map.entry("body_part", "body part"));

    private final TransactionTemplate tx;
    private final JdbcClient jdbc;
    private final AdminCenterController centers;
    private final AdminAccountController accounts;
    private final AdminMemberController members;
    private final RoutineController routines;

    public AdminActivityController(JdbcClient jdbc, AdminCenterController centers, AdminAccountController accounts, AdminMemberController members, RoutineController routines, TransactionTemplate tx) {
        this.tx = tx;
        this.jdbc = jdbc;
        this.centers = centers;
        this.accounts = accounts;
        this.members = members;
        this.routines = routines;
    }

    private Rules rules(Map<String, String> params, List<String> orders, boolean after) {
        Rules r = new Rules(params, ATTRS).integerBetween("center_id", Integer.MIN_VALUE, Integer.MAX_VALUE).integerBetween("trainer_id", Integer.MIN_VALUE, Integer.MAX_VALUE)
                .integerBetween("center_user_id", Integer.MIN_VALUE, Integer.MAX_VALUE);
        return r;
    }

    private Rules finish(Rules r, List<String> orders, boolean after) {
        r.string("word", 500).date("started_at").date("ended_at");
        if (after) {
            r.afterOrEqual("ended_at", "started_at");
        }
        return r.in("order_by", orders).in("order_direction", List.of("asc", "desc")).integerBetween("page", 1, Integer.MAX_VALUE).integerBetween("per_page", 1, Integer.MAX_VALUE);
    }

    private static long id(Object v) {
        return ((Number) v).longValue();
    }

    private static boolean truthy(String v) {
        return "1".equals(v.trim());
    }

    private static Object ts(Object v) {
        return v instanceof java.sql.Timestamp t ? t.toLocalDateTime() : v;
    }

    private void eq(Rules rules, Map<String, Object> bind, StringBuilder w, String field) {
        if (rules.filled(field)) {
            w.append(" and t.").append(field).append(" = :").append(field);
            bind.put(field, Long.parseLong(rules.get(field).trim()));
        }
    }

    private void within(Rules rules, Map<String, Object> bind, StringBuilder w, String column) {
        if (rules.filled("started_at")) {
            w.append(" and t.").append(column).append(" >= :from");
            bind.put("from", AdminMemberController.day(rules.get("started_at")).atStartOfDay());
        }
        if (rules.filled("ended_at")) {
            w.append(" and t.").append(column).append(" <= :to");
            bind.put("to", AdminMemberController.day(rules.get("ended_at")).atTime(23, 59, 59));
        }
    }

    private Map<String, Object> list(String table, String where, Map<String, Object> bind, Rules rules, Map<String, String> params, HttpServletRequest request,
            Function<List<Map<String, Object>>, List<Map<String, Object>>> render) {
        String order = " order by t.created_at desc, t.id desc";
        if (rules.filled("order_by")) {
            String dir = "asc".equals(rules.get("order_direction")) ? "asc" : "desc";
            String col = rules.get("order_by");
            order = " order by t.`" + col + "` " + dir + ("id".equals(col) ? "" : ", t.id " + dir);
        }
        int perPage = rules.filled("per_page") ? Integer.parseInt(rules.get("per_page")) : 10;
        int page = Paginator.pageOf(params.get("page"));
        long total = jdbc.sql("select count(*) from " + table + " t" + where).params(bind).query(Long.class).single();
        List<Map<String, Object>> rows = jdbc.sql("select t.* from " + table + " t" + where + order + " limit :limit offset :offset").params(bind)
                .param("limit", perPage).param("offset", (long) (page - 1) * perPage).query().listOfRows();
        return Paginator.of(render.apply(rows), total, page, perPage, request.getRequestURL().toString());
    }

    private Map<String, Object> show(String table, String idText, String model, boolean soft, Function<List<Map<String, Object>>, List<Map<String, Object>>> render) {
        List<Map<String, Object>> found = idText.matches("\\d{1,18}")
                ? jdbc.sql("select t.* from " + table + " t where t.id = :id" + (soft ? " and t.deleted_at is null" : "")).param("id", Long.parseLong(idText)).query().listOfRows() : List.of();
        if (found.isEmpty()) {
            throw new ModelNotFoundException("App\\Models\\" + model, idText);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", render.apply(found).get(0));
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }

    // ---- 루틴 ----

    private List<Map<String, Object>> routineList(List<Map<String, Object>> rows, boolean detail) {
        List<Long> ids = rows.stream().map(r -> id(r.get("id"))).toList();
        Map<Long, List<Map<String, Object>>> ex = routines.exercises(ids, detail);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> m = routines.resource(r, ex.getOrDefault(id(r.get("id")), List.of()), true);
            if (!detail) {
                m.remove("routine_exercises");
            }
            out.add(m);
        }
        return out;
    }

    @GetMapping("/api/admin/routines")
    Map<String, Object> routineIndex(@RequestParam Map<String, String> params, HttpServletRequest request) {
        List<String> orders = List.of("id", "title", "created_at");
        Rules rules = finish(rules(params, orders, false).in("body_part", List.of("LOWER", "UPPER", "CHEST", "BACK", "SHOULDER", "CORE", "FULL_BODY", "CARDIO"))
                .in("difficulty", List.of("BEGINNER", "NOVICE", "INTERMEDIATE", "ADVANCED")).bool("is_draft"), orders, false);
        rules.validate();
        Map<String, Object> bind = new HashMap<>();
        StringBuilder w = new StringBuilder(" where t.deleted_at is null");
        eq(rules, bind, w, "center_id");
        eq(rules, bind, w, "trainer_id");
        eq(rules, bind, w, "center_user_id");
        for (String f : List.of("body_part", "difficulty")) {
            if (rules.filled(f)) {
                w.append(" and t.").append(f).append(" = :").append(f);
                bind.put(f, rules.get(f));
            }
        }
        if (rules.filled("is_draft")) {
            w.append(" and t.is_draft = ").append(truthy(rules.get("is_draft")) ? 1 : 0);
        }
        if (rules.filled("word")) {
            w.append(" and t.title like :word");
            bind.put("word", "%" + rules.get("word") + "%");
        }
        within(rules, bind, w, "created_at");
        return list("routines", w.toString(), bind, rules, params, request, rows -> routineList(rows, false));
    }

    @GetMapping("/api/admin/routines/{id}")
    Map<String, Object> routineShow(@PathVariable("id") String id) {
        return show("routines", id, "Routine", true, rows -> routineList(rows, true));
    }

    // ---- PT 예약 ----

    private List<Map<String, Object>> ptBookings(List<Map<String, Object>> rows) {
        Map<Long, Map<String, Object>> trainers = accounts.nested("trainer", rows.stream().map(r -> id(r.get("trainer_id"))).distinct().toList(), false);
        Map<Long, Map<String, Object>> cu = members.membersOf(rows.stream().map(r -> id(r.get("center_user_id"))).distinct().toList());
        Map<Long, Map<String, Object>> cache = new HashMap<>();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id(r.get("id")));
            m.put("center_id", id(r.get("center_id")));
            m.put("center_user_id", id(r.get("center_user_id")));
            m.put("trainer_id", id(r.get("trainer_id")));
            m.put("pt_product_id", r.get("pt_product_id") == null ? null : id(r.get("pt_product_id")));
            m.put("pt_ticket_id", r.get("pt_ticket_id") == null ? null : id(r.get("pt_ticket_id")));
            m.put("product_name", r.get("product_name"));
            m.put("lesson_minutes", ((Number) r.get("lesson_minutes")).intValue());
            m.put("scheduled_started_at", Dates.plain(r.get("scheduled_started_at")));
            m.put("scheduled_ended_at", Dates.plain(r.get("scheduled_ended_at")));
            m.put("purposes", PtBookingController.purposes(r.get("purposes")));
            m.put("description", r.get("description"));
            m.put("status", r.get("status"));
            m.put("responded_at", Dates.plain(r.get("responded_at")));
            m.put("canceled_at", Dates.plain(r.get("canceled_at")));
            m.put("is_expired", r.get("expired_at") != null ? 1 : 0);
            m.put("rescheduled_at", Dates.plain(r.get("rescheduled_at")));
            m.put("created_at", Dates.isoUtc(Dates.plain(ts(r.get("created_at")))));
            m.put("trainer", trainers.get(id(r.get("trainer_id"))));
            m.put("center", cache.computeIfAbsent(id(r.get("center_id")), centers::embedded));
            m.put("center_user", cu.get(id(r.get("center_user_id"))));
            out.add(m);
        }
        return out;
    }

    @GetMapping("/api/admin/pt-bookings")
    Map<String, Object> ptBookingIndex(@RequestParam Map<String, String> params, HttpServletRequest request) {
        List<String> orders = List.of("id", "scheduled_started_at", "created_at", "responded_at");
        Rules rules = finish(rules(params, orders, true).in("status", List.of("PENDING", "ACCEPTED", "REJECTED", "CANCELED")), orders, true);
        rules.validate();
        Map<String, Object> bind = new HashMap<>();
        StringBuilder w = new StringBuilder(" where 1 = 1");
        eq(rules, bind, w, "center_id");
        eq(rules, bind, w, "trainer_id");
        eq(rules, bind, w, "center_user_id");
        if (rules.filled("status")) {
            w.append(" and t.status = :status");
            bind.put("status", rules.get("status"));
        }
        within(rules, bind, w, "scheduled_started_at");
        return list("pt_bookings", w.toString(), bind, rules, params, request, this::ptBookings);
    }

    @GetMapping("/api/admin/pt-bookings/{id}")
    Map<String, Object> ptBookingShow(@PathVariable("id") String id) {
        return show("pt_bookings", id, "PtBooking", false, this::ptBookings);
    }

    // ---- 상담 ----

    private List<Map<String, Object>> consultations(List<Map<String, Object>> rows) {
        Map<Long, Map<String, Object>> cu = members.membersOf(rows.stream().map(r -> id(r.get("center_user_id"))).distinct().toList());
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id(r.get("id")));
            m.put("center_id", id(r.get("center_id")));
            m.put("center_user_id", id(r.get("center_user_id")));
            m.put("purpose", r.get("purpose"));
            m.put("visited_at", Dates.plain(r.get("visited_at")));
            m.put("description", r.get("description"));
            m.put("status", r.get("status"));
            m.put("reject_reason", r.get("reject_reason"));
            m.put("answered_at", Dates.plain(r.get("answered_at")));
            m.put("created_at", Dates.isoUtc(Dates.plain(ts(r.get("created_at")))));
            m.put("center_user", cu.get(id(r.get("center_user_id"))));
            out.add(m);
        }
        return out;
    }

    @GetMapping("/api/admin/consultations")
    Map<String, Object> consultationIndex(@RequestParam Map<String, String> params, HttpServletRequest request) {
        List<String> orders = List.of("id", "visited_at", "created_at", "answered_at");
        Rules rules = finish(new Rules(params, ATTRS).integerBetween("center_id", Integer.MIN_VALUE, Integer.MAX_VALUE)
                .in("status", List.of("PENDING", "ACCEPTED", "REJECTED")).in("purpose", List.of("MEMBERSHIP", "PT")), orders, true);
        rules.validate();
        Map<String, Object> bind = new HashMap<>();
        StringBuilder w = new StringBuilder(" where 1 = 1");
        eq(rules, bind, w, "center_id");
        if (rules.filled("word")) {
            w.append(" and exists (select 1 from center_users cu where cu.id = t.center_user_id and cu.name = :word)");
            bind.put("word", rules.get("word"));
        }
        for (String f : List.of("status", "purpose")) {
            if (rules.filled(f)) {
                w.append(" and t.").append(f).append(" = :").append(f);
                bind.put(f, rules.get(f));
            }
        }
        within(rules, bind, w, "created_at");
        return list("consultations", w.toString(), bind, rules, params, request, this::consultations);
    }

    @GetMapping("/api/admin/consultations/{id}")
    Map<String, Object> consultationShow(@PathVariable("id") String id) {
        return show("consultations", id, "Consultation", false, this::consultations);
    }

    // ---- 쓰기 (PHP Admin 상담, 루틴, PT 신청의 destroy 와 상담 update) ----

    private Map<String, Object> done() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", true);
        out.put("data", null);
        out.put("message", "성공적으로 처리되었습니다.");
        return out;
    }

    @DeleteMapping("/api/admin/consultations")
    Map<String, Object> consultationDestroy(@RequestBody(required = false) Map<String, Object> body) {
        List<Long> ids = AdminCatalogController.validateIds(body);
        jdbc.sql("delete from consultations where id in (:ids)").param("ids", ids).update();
        return done();
    }

    @DeleteMapping("/api/admin/routines")
    Map<String, Object> routineDestroy(@RequestBody(required = false) Map<String, Object> body) {
        List<Long> ids = AdminCatalogController.validateIds(body);
        jdbc.sql("update routines set deleted_at = :now, updated_at = :now where id in (:ids) and deleted_at is null")
                .param("now", LocalDateTime.now(Dates.SEOUL).withNano(0)).param("ids", ids).update();
        return done();
    }

    @DeleteMapping("/api/admin/pt-bookings")
    Map<String, Object> ptBookingDestroy(@RequestBody(required = false) Map<String, Object> body) {
        List<Long> ids = AdminCatalogController.validateIds(body);
        String rejected = tx.execute(st -> {
            List<Map<String, Object>> found = jdbc.sql("select id, status from pt_bookings where id in (:ids) order by id for update").param("ids", ids).query().listOfRows();
            List<Long> keys = found.stream().map(r -> id(r.get("id"))).toList();
            if (keys.isEmpty()) {
                return null;
            }
            boolean hasLesson = jdbc.sql("select count(*) from lessons where pt_booking_id in (:k)").param("k", keys).query(Long.class).single() > 0;
            if (hasLesson || found.stream().anyMatch(r -> "ACCEPTED".equals(r.get("status")))) {
                return "수업이 생긴 신청은 지울 수 없습니다.";
            }
            if (jdbc.sql("select count(*) from payments where pt_booking_id in (:k) and status = 'PAID'").param("k", keys).query(Long.class).single() > 0) {
                return "결제한 신청은 지울 수 없습니다. 반려나 취소로 환불된 뒤에 지워주세요.";
            }
            jdbc.sql("delete from pt_bookings where id in (:k)").param("k", keys).update();
            return null;
        });
        if (rejected != null) {
            throw new FailedException(rejected);
        }
        return done();
    }

    @RequestMapping(value = "/api/admin/consultations/{id}", method = {RequestMethod.PATCH, RequestMethod.PUT})
    Map<String, Object> consultationUpdate(@PathVariable("id") String idText, @RequestBody(required = false) Map<String, Object> body) {
        List<Map<String, Object>> found = idText.matches("\\d{1,18}") ? jdbc.sql("select * from consultations where id = :id").param("id", Long.parseLong(idText)).query().listOfRows() : List.of();
        if (found.isEmpty()) {
            throw new ModelNotFoundException("App\\Models\\Consultation", idText);
        }
        Map<String, Object> in = body == null ? Map.of() : body;
        Rules r = Rules.ofBody(in, Map.of("status", "상태", "reject_reason", "반려 사유", "description", "설명"));
        r.required("purpose").in("purpose", List.of("MEMBERSHIP", "PT"));
        r.required("visited_at").date("visited_at");
        for (String f : List.of("description", "reject_reason")) {
            if (in.get(f) != null && !(in.get(f) instanceof String)) {
                r.addError(f, "description".equals(f) ? "설명" : "반려 사유", ":attribute(은)는 문자열이어야 합니다.");
            } else {
                if ("reject_reason".equals(f) && "REJECTED".equals(in.get("status"))) {
                    r.required(f);
                }
                r.string(f, 200);
            }
        }
        r.required("status").in("status", List.of("PENDING", "ACCEPTED", "REJECTED"));
        r.validate();
        long id = id(found.get(0).get("id"));
        String desc = r.filled("description") && !r.get("description").isEmpty() ? r.get("description") : null;
        String reason = r.filled("reject_reason") && !r.get("reject_reason").isEmpty() ? r.get("reject_reason") : null;
        LocalDateTime visited = AdminTrainerController.verifiedAt(r.get("visited_at"));
        jdbc.sql("update consultations set updated_at = if(purpose <=> :p and visited_at <=> :v and description <=> :d and status <=> :s and reject_reason <=> :rr, updated_at, :now), purpose = :p, visited_at = :v, description = :d, status = :s, reject_reason = :rr where id = :id")
                .param("p", r.get("purpose")).param("v", visited).param("d", desc, java.sql.Types.VARCHAR).param("s", r.get("status")).param("rr", reason, java.sql.Types.VARCHAR)
                .param("now", LocalDateTime.now(Dates.SEOUL).withNano(0)).param("id", id).update();
        return show("consultations", String.valueOf(id), "Consultation", false, this::consultations);
    }

    @RequestMapping(value = "/api/admin/routines/{id}", method = {RequestMethod.PATCH, RequestMethod.PUT})
    Map<String, Object> routineUpdate(@PathVariable("id") String idText, @RequestBody(required = false) Map<String, Object> body) {
        List<Map<String, Object>> found = idText.matches("\\d{1,18}") ? jdbc.sql("select * from routines where id = :id and deleted_at is null").param("id", Long.parseLong(idText)).query().listOfRows() : List.of();
        if (found.isEmpty()) {
            throw new ModelNotFoundException("App\\Models\\Routine", idText);
        }
        Map<String, Object> in = body == null ? Map.of() : body;
        Object draft = found.get(0).get("is_draft");
        boolean saved = !(Boolean.TRUE.equals(draft) || (draft instanceof Number n && n.intValue() != 0));
        Rules r = Rules.ofBody(in, Map.of("title", "제목"));
        if (in.get("title") != null && !(in.get("title") instanceof String)) {
            r.addError("title", "제목", ":attribute(은)는 문자열이어야 합니다.");
        } else {
            r.required("title").string("title", 50);
        }
        if (saved) {
            r.required("body_part").required("difficulty").required("target_minutes");
        }
        r.in("body_part", List.of("LOWER", "UPPER", "CHEST", "BACK", "SHOULDER", "CORE", "FULL_BODY", "CARDIO"));
        r.in("difficulty", List.of("BEGINNER", "NOVICE", "INTERMEDIATE", "ADVANCED"));
        r.integerBetween("target_minutes", 1, 999);
        r.validate();
        long id = id(found.get(0).get("id"));
        Object minutes = r.filled("target_minutes") ? (Object) Long.parseLong(r.get("target_minutes").replaceFirst("^\\+", "")) : null;
        jdbc.sql("update routines set updated_at = if(title <=> :t and body_part <=> :b and difficulty <=> :d and target_minutes <=> :m, updated_at, :now), title = :t, body_part = :b, difficulty = :d, target_minutes = :m where id = :id")
                .param("t", r.get("title")).param("b", r.filled("body_part") ? r.get("body_part") : null, java.sql.Types.VARCHAR).param("d", r.filled("difficulty") ? r.get("difficulty") : null, java.sql.Types.VARCHAR)
                .param("m", minutes, java.sql.Types.INTEGER).param("now", LocalDateTime.now(Dates.SEOUL).withNano(0)).param("id", id).update();
        return show("routines", String.valueOf(id), "Routine", true, rows -> routineList(rows, true));
    }
}
