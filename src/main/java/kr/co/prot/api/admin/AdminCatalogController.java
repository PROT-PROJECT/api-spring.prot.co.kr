package kr.co.prot.api.admin;

import jakarta.servlet.http.HttpServletRequest;
import java.time.Duration;
import java.time.LocalDateTime;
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
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\\Admin\\CheckInController, MembershipProductController, PtProductController, ExerciseController 의 index, show */
@RestController
public class AdminCatalogController {

    private static final Map<String, String> ATTRS = Map.ofEntries(
            Map.entry("per_page", "페이지 크기"), Map.entry("word", "검색어"), Map.entry("started_at", "시작일"), Map.entry("ended_at", "종료일"),
            Map.entry("order_by", "정렬 기준"), Map.entry("order_direction", "정렬 방향"), Map.entry("is_visible", "is visible"), Map.entry("part", "part"), Map.entry("type", "유형"));

    private final JdbcClient jdbc;
    private final AdminCenterController centers;
    private final AdminAccountController accounts;
    private final AdminMemberController members;

    public AdminCatalogController(JdbcClient jdbc, AdminCenterController centers, AdminAccountController accounts, AdminMemberController members) {
        this.jdbc = jdbc;
        this.centers = centers;
        this.accounts = accounts;
        this.members = members;
    }

    private Rules rules(Map<String, String> params, List<String> orders) {
        return new Rules(params, ATTRS).integerBetween("center_id", Integer.MIN_VALUE, Integer.MAX_VALUE).integerBetween("center_user_id", Integer.MIN_VALUE, Integer.MAX_VALUE)
                .integerBetween("trainer_id", Integer.MIN_VALUE, Integer.MAX_VALUE).in("type", List.of("NORMAL", "TRIAL")).bool("is_visible")
                .in("part", List.of("LOWER", "UPPER", "CHEST", "BACK", "SHOULDER", "CORE", "FULL_BODY", "CARDIO")).string("word", 500)
                .date("started_at").date("ended_at").in("order_by", orders).in("order_direction", List.of("asc", "desc"))
                .integerBetween("page", 1, Integer.MAX_VALUE).integerBetween("per_page", 1, Integer.MAX_VALUE);
    }

    private static boolean truthy(String v) {
        return List.of("1", "true", "on", "yes").contains(v.trim().toLowerCase());
    }

    private Map<String, Object> list(String table, String where, Map<String, Object> bind, Rules rules, Map<String, String> params, HttpServletRequest request,
            String defaultOrder, Function<List<Map<String, Object>>, List<Map<String, Object>>> render) {
        String order = defaultOrder;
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

    private Map<String, Object> show(String table, String idText, String model, boolean softDeletes, Function<List<Map<String, Object>>, List<Map<String, Object>>> render) {
        List<Map<String, Object>> found = idText.matches("\\d{1,18}")
                ? jdbc.sql("select t.* from " + table + " t where t.id = :id" + (softDeletes ? " and t.deleted_at is null" : "")).param("id", Long.parseLong(idText)).query().listOfRows() : List.of();
        if (found.isEmpty()) {
            throw new ModelNotFoundException("App\\Models\\" + model, idText);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", render.apply(found).get(0));
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }

    private static long id(Object v) {
        return ((Number) v).longValue();
    }

    private static int asInt(Object v) {
        return v instanceof Boolean b ? (b ? 1 : 0) : ((Number) v).intValue();
    }

    private void centerFilter(Rules rules, Map<String, Object> bind, StringBuilder where) {
        if (rules.filled("center_id")) {
            where.append(" and t.center_id = :c");
            bind.put("c", Long.parseLong(rules.get("center_id").trim()));
        }
    }

    // ---- 체크인 ----

    private List<Map<String, Object>> checkIns(List<Map<String, Object>> rows) {
        Map<Long, Map<String, Object>> cu = members.membersOf(rows.stream().map(r -> id(r.get("center_user_id"))).distinct().toList());
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            LocalDateTime in = (LocalDateTime) r.get("checked_in_at");
            LocalDateTime o = (LocalDateTime) r.get("checked_out_at");
            boolean auto = asInt(r.get("is_auto_checked_out")) == 1;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id(r.get("id")));
            m.put("center_user_id", id(r.get("center_user_id")));
            m.put("method", r.get("method"));
            m.put("checked_in_on", Dates.plain(r.get("checked_in_on")));
            m.put("checked_in_at", Dates.plain(in));
            m.put("checked_out_at", Dates.plain(o));
            m.put("is_auto_checked_out", asInt(r.get("is_auto_checked_out")));
            m.put("duration_minutes", o == null || auto ? null : Duration.between(in, o).abs().toMinutes());
            m.put("center_user", cu.get(id(r.get("center_user_id"))));
            out.add(m);
        }
        return out;
    }

    @GetMapping("/api/admin/check-ins")
    Map<String, Object> checkInIndex(@RequestParam Map<String, String> params, HttpServletRequest request) {
        Rules rules = rules(params, List.of("id", "checked_in_at"));
        rules.validate();
        Map<String, Object> bind = new HashMap<>();
        StringBuilder w = new StringBuilder(" where 1 = 1");
        centerFilter(rules, bind, w);
        if (rules.filled("center_user_id")) {
            w.append(" and t.center_user_id = :cu");
            bind.put("cu", Long.parseLong(rules.get("center_user_id").trim()));
        }
        if (rules.filled("started_at")) {
            w.append(" and t.checked_in_on >= :from");
            bind.put("from", AdminMemberController.day(rules.get("started_at")));
        }
        if (rules.filled("ended_at")) {
            w.append(" and t.checked_in_on <= :to");
            bind.put("to", AdminMemberController.day(rules.get("ended_at")));
        }
        return list("check_ins", w.toString(), bind, rules, params, request, " order by t.created_at desc, t.id desc", this::checkIns);
    }

    @GetMapping("/api/admin/check-ins/{id}")
    Map<String, Object> checkInShow(@PathVariable("id") String id) {
        return show("check_ins", id, "CheckIn", false, this::checkIns);
    }

    // ---- 회원권 상품 ----

    private List<Map<String, Object>> membershipProducts(List<Map<String, Object>> rows) {
        Map<Long, Map<String, Object>> cache = new HashMap<>();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id(r.get("id")));
            m.put("name", r.get("name"));
            m.put("months", asInt(r.get("months")));
            m.put("price", id(r.get("price")));
            m.put("is_visible", asInt(r.get("is_visible")));
            m.put("order", id(r.get("order")));
            m.put("center", cache.computeIfAbsent(id(r.get("center_id")), centers::embedded));
            out.add(m);
        }
        return out;
    }

    private String productWhere(Rules rules, Map<String, Object> bind) {
        StringBuilder w = new StringBuilder(" where t.deleted_at is null");
        centerFilter(rules, bind, w);
        if (rules.filled("trainer_id")) {
            w.append(" and t.trainer_id = :tr");
            bind.put("tr", Long.parseLong(rules.get("trainer_id").trim()));
        }
        if (rules.filled("type")) {
            w.append(" and t.type = :type");
            bind.put("type", rules.get("type"));
        }
        if (rules.filled("is_visible")) {
            w.append(" and t.is_visible = ").append(truthy(rules.get("is_visible")) ? 1 : 0);
        }
        if (rules.filled("word")) {
            w.append(" and t.name like :word");
            bind.put("word", "%" + rules.get("word") + "%");
        }
        return w.toString();
    }

    @GetMapping("/api/admin/membership-products")
    Map<String, Object> membershipProductIndex(@RequestParam Map<String, String> params, HttpServletRequest request) {
        Rules rules = rules(params, List.of("id", "order", "price"));
        rules.validate();
        Map<String, Object> bind = new HashMap<>();
        return list("membership_products", productWhere(rules, bind), bind, rules, params, request, " order by t.created_at desc, t.id desc", this::membershipProducts);
    }

    @GetMapping("/api/admin/membership-products/{id}")
    Map<String, Object> membershipProductShow(@PathVariable("id") String id) {
        return show("membership_products", id, "MembershipProduct", true, this::membershipProducts);
    }

    // ---- PT 상품 ----

    private List<Map<String, Object>> ptProducts(List<Map<String, Object>> rows) {
        Map<Long, Map<String, Object>> trainers = accounts.nested("trainer", rows.stream().map(r -> id(r.get("trainer_id"))).distinct().toList(), false);
        Map<Long, Map<String, Object>> cache = new HashMap<>();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            long price = id(r.get("price"));
            long count = id(r.get("lesson_count"));
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id(r.get("id")));
            m.put("trainer_id", id(r.get("trainer_id")));
            m.put("type", r.get("type"));
            m.put("name", r.get("name"));
            m.put("subtitle", r.get("subtitle"));
            m.put("lesson_count", count);
            m.put("lesson_minutes", id(r.get("lesson_minutes")));
            m.put("price", price);
            m.put("valid_months", id(r.get("valid_months")));
            m.put("is_visible", asInt(r.get("is_visible")));
            m.put("order", id(r.get("order")));
            m.put("price_per_lesson", price / count);
            m.put("trainer", trainers.get(id(r.get("trainer_id"))));
            m.put("center", cache.computeIfAbsent(id(r.get("center_id")), centers::embedded));
            out.add(m);
        }
        return out;
    }

    @GetMapping("/api/admin/pt-products")
    Map<String, Object> ptProductIndex(@RequestParam Map<String, String> params, HttpServletRequest request) {
        Rules rules = rules(params, List.of("id", "order", "price"));
        rules.validate();
        Map<String, Object> bind = new HashMap<>();
        return list("pt_products", productWhere(rules, bind), bind, rules, params, request, " order by t.created_at desc, t.id desc", this::ptProducts);
    }

    @GetMapping("/api/admin/pt-products/{id}")
    Map<String, Object> ptProductShow(@PathVariable("id") String id) {
        return show("pt_products", id, "PtProduct", true, this::ptProducts);
    }

    // ---- 운동 ----

    private List<Map<String, Object>> exercises(List<Map<String, Object>> rows) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id(r.get("id")));
            m.put("name", r.get("name"));
            m.put("equipment", r.get("equipment"));
            m.put("part", r.get("part"));
            m.put("order", id(r.get("order")));
            out.add(m);
        }
        return out;
    }

    @GetMapping("/api/admin/exercises")
    Map<String, Object> exerciseIndex(@RequestParam Map<String, String> params, HttpServletRequest request) {
        Rules rules = rules(params, List.of("id", "name", "order"));
        rules.validate();
        Map<String, Object> bind = new HashMap<>();
        StringBuilder w = new StringBuilder(" where t.deleted_at is null");
        if (rules.filled("part")) {
            w.append(" and t.part = :part");
            bind.put("part", rules.get("part"));
        }
        if (rules.filled("word")) {
            w.append(" and (t.name like :word or t.equipment like :word)");
            bind.put("word", "%" + rules.get("word") + "%");
        }
        return list("exercises", w.toString(), bind, rules, params, request, " order by t.`order`, t.id", this::exercises);
    }

    @GetMapping("/api/admin/exercises/{id}")
    Map<String, Object> exerciseShow(@PathVariable("id") String id) {
        return show("exercises", id, "Exercise", true, this::exercises);
    }
}
