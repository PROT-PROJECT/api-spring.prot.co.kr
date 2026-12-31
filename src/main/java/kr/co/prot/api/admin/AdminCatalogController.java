package kr.co.prot.api.admin;

import jakarta.servlet.http.HttpServletRequest;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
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
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.RequestBody;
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
            m.put("pause_rule", kr.co.prot.api.common.PauseRule.parse(r.get("pause_rule")));
            m.put("order", id(r.get("order")));
            m.put("center", cache.computeIfAbsent(id(r.get("center_id")), centers::embedded));
            out.add(m);
        }
        return out;
    }

    // hasTrainer: 회원권 상품에는 trainer_id 열이 없어 PHP 는 그 필터를 무시한다
    private String productWhere(Rules rules, Map<String, Object> bind, boolean hasTrainer) {
        StringBuilder w = new StringBuilder(" where t.deleted_at is null");
        centerFilter(rules, bind, w);
        if (hasTrainer && rules.filled("trainer_id")) {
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
        return list("membership_products", productWhere(rules, bind, false), bind, rules, params, request, " order by t.created_at desc, t.id desc", this::membershipProducts);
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
            m.put("valid_days", r.get("valid_days") == null ? null : id(r.get("valid_days")));
            m.put("is_visible", asInt(r.get("is_visible")));
            m.put("pause_rule", kr.co.prot.api.common.PauseRule.parse(r.get("pause_rule")));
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
        return list("pt_products", productWhere(rules, bind, true), bind, rules, params, request, " order by t.created_at desc, t.id desc", this::ptProducts);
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

    // ---- 쓰기 (PHP Admin\\MembershipProductController, PtProductController 의 update, destroy) ----

    private Rules visibleRule(Rules r, Map<String, Object> in) {
        Rules v = Rules.ofBody(in, Map.of()).required("is_visible").bool("is_visible");
        return r.merge(v);
    }

    @org.springframework.web.bind.annotation.RequestMapping(value = "/api/admin/membership-products/{id}", method = {org.springframework.web.bind.annotation.RequestMethod.PATCH, org.springframework.web.bind.annotation.RequestMethod.PUT})
    Map<String, Object> membershipProductUpdate(@PathVariable("id") String idText, @RequestBody(required = false) Map<String, Object> body) {
        Map<String, Object> product = find("membership_products", idText, "MembershipProduct");
        Map<String, Object> in = body == null ? Map.of() : body;
        Rules r = visibleRule(kr.co.prot.api.owner.OwnerCatalogController.membershipFields(in), in);
        r.validate();
        Rules v = Rules.ofBody(in, Map.of());
        long id = id(product.get("id"));
        jdbc.sql("update membership_products set updated_at = if(name <=> :n and months <=> :m and price <=> :p and is_visible <=> :v, updated_at, :now), name = :n, months = :m, price = :p, is_visible = :v where id = :id")
                .param("n", r.get("name")).param("m", Integer.parseInt(r.get("months").replaceFirst("^\\+", ""))).param("p", Long.parseLong(r.get("price").replaceFirst("^\\+", "")))
                .param("v", Integer.parseInt(v.get("is_visible") == null ? "0" : v.get("is_visible"))).param("now", LocalDateTime.now(Dates.SEOUL)).param("id", id).update();
        return show("membership_products", String.valueOf(id), "MembershipProduct", true, this::membershipProducts);
    }

    @org.springframework.web.bind.annotation.RequestMapping(value = "/api/admin/pt-products/{id}", method = {org.springframework.web.bind.annotation.RequestMethod.PATCH, org.springframework.web.bind.annotation.RequestMethod.PUT})
    Map<String, Object> ptProductUpdate(@PathVariable("id") String idText, @RequestBody(required = false) Map<String, Object> body) {
        Map<String, Object> product = find("pt_products", idText, "PtProduct");
        Map<String, Object> in = body == null ? Map.of() : body;
        // 일수, 기간 없는 상품은 개월이 0 이다. 관리자 화면에서는 기간 종류를 바꾸지 않는다
        boolean monthly = product.get("valid_days") == null;
        Rules r = visibleRule(kr.co.prot.api.trainerapp.TrainerCatalogController.ptFields(in, monthly ? 1 : 0), in);
        r.required("valid_months");
        r.validate();
        Rules v = Rules.ofBody(in, Map.of());
        long price = Long.parseLong(r.get("price"));
        long id = id(product.get("id"));
        jdbc.sql("update pt_products set updated_at = if(type <=> :type and name <=> :n and subtitle <=> :sub and lesson_count <=> :lc and lesson_minutes <=> :lm and price <=> :p and valid_months <=> :vm and is_visible <=> :v, updated_at, :now), "
                + "type = :type, name = :n, subtitle = :sub, lesson_count = :lc, lesson_minutes = :lm, price = :p, valid_months = :vm, is_visible = :v where id = :id")
                .param("type", price == 0 ? "TRIAL" : "NORMAL").param("n", r.get("name")).param("sub", r.get("subtitle"), java.sql.Types.VARCHAR)
                .param("lc", kr.co.prot.api.trainerapp.TrainerCatalogController.num(r, "lesson_count")).param("lm", kr.co.prot.api.trainerapp.TrainerCatalogController.num(r, "lesson_minutes"))
                .param("p", price).param("vm", monthly ? kr.co.prot.api.trainerapp.TrainerCatalogController.num(r, "valid_months") : 0)
                .param("v", Integer.parseInt(v.get("is_visible") == null ? "0" : v.get("is_visible"))).param("now", LocalDateTime.now(Dates.SEOUL)).param("id", id).update();
        return show("pt_products", String.valueOf(id), "PtProduct", true, this::ptProducts);
    }

    @DeleteMapping("/api/admin/membership-products")
    Map<String, Object> membershipProductDestroy(@RequestBody(required = false) Map<String, Object> body) {
        return softDelete("membership_products", body);
    }

    @DeleteMapping("/api/admin/pt-products")
    Map<String, Object> ptProductDestroy(@RequestBody(required = false) Map<String, Object> body) {
        return softDelete("pt_products", body);
    }

    private Map<String, Object> find(String table, String idText, String model) {
        List<Map<String, Object>> found = idText.matches("\\d{1,18}")
                ? jdbc.sql("select * from " + table + " where id = :id and deleted_at is null").param("id", Long.parseLong(idText)).query().listOfRows() : List.of();
        if (found.isEmpty()) {
            throw new ModelNotFoundException("App\\Models\\" + model, idText);
        }
        return found.get(0);
    }

    /** 관리자 목록 삭제 공통 검사: ids 는 정수 배열 */
    public static List<Long> validateIds(Map<String, Object> body) {
        Rules r = Rules.ofBody(Map.of(), Map.of());
        Object ids = body == null ? null : body.get("ids");
        List<Long> out = new ArrayList<>();
        if (ids == null || (ids instanceof List<?> l0 && l0.isEmpty())) {
            r.addErrorAlso("ids", "선택 항목", ":attribute(을)를 입력해주세요.");
        } else if (!(ids instanceof List<?> list)) {
            r.addErrorAlso("ids", "선택 항목", ":attribute(은)는 배열이어야 합니다.");
        } else {
            for (int i = 0; i < list.size(); i++) {
                Object v = list.get(i);
                String key = "ids." + i;
                if (v == null || v.toString().isEmpty()) {
                    r.addErrorAlso(key, "선택 항목", ":attribute(을)를 입력해주세요.");
                } else if (!v.toString().matches("[+-]?\\d{1,18}")) {
                    r.addErrorAlso(key, "선택 항목", ":attribute(은)는 정수여야 합니다.");
                } else {
                    out.add(Long.parseLong(v.toString().replaceFirst("^\\+", "")));
                }
            }
        }
        r.validate();
        return out;
    }

    private Map<String, Object> softDelete(String table, Map<String, Object> body) {
        List<Long> ids = validateIds(body);
        jdbc.sql("update " + table + " set deleted_at = :now, updated_at = :now where id in (:ids) and deleted_at is null")
                .param("now", LocalDateTime.now(Dates.SEOUL).withNano(0)).param("ids", ids).update();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", true);
        out.put("data", null);
        out.put("message", "성공적으로 처리되었습니다.");
        return out;
    }

    // ---- 관리자 운동 (PHP Admin\\ExerciseController store, update, destroy) ----

    private Rules exerciseRules(Map<String, Object> in) {
        Rules r = Rules.ofBody(in, Map.of("name", "이름", "order", "정렬순서"));
        for (String f : List.of("name", "equipment")) {
            if (in.get(f) != null && !(in.get(f) instanceof String)) {
                r.addError(f, "name".equals(f) ? "이름" : f, ":attribute(은)는 문자열이어야 합니다.");
            }
        }
        if (!(in.get("name") != null && !(in.get("name") instanceof String))) {
            r.required("name").string("name", 50);
        }
        if (!(in.get("equipment") != null && !(in.get("equipment") instanceof String))) {
            r.string("equipment", 50);
        }
        r.required("part").in("part", List.of("LOWER", "UPPER", "CHEST", "BACK", "SHOULDER", "CORE", "FULL_BODY", "CARDIO"));
        r.integerBetween("order", 0, Long.MAX_VALUE);
        r.validate();
        return r;
    }

    private long exerciseOrder(Rules r) {
        return r.filled("order") ? Long.parseLong(r.get("order").replaceFirst("^\\+", ""))
                : jdbc.sql("select coalesce(max(`order`), 0) + 1 from exercises where deleted_at is null").query(Long.class).single();
    }

    @org.springframework.web.bind.annotation.PostMapping("/api/admin/exercises")
    Map<String, Object> exerciseStore(@RequestBody(required = false) Map<String, Object> body) {
        Rules r = exerciseRules(body == null ? Map.of() : body);
        LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
        org.springframework.jdbc.support.GeneratedKeyHolder keys = new org.springframework.jdbc.support.GeneratedKeyHolder();
        jdbc.sql("insert into exercises (name, equipment, part, `order`, created_at, updated_at) values (:n, :e, :p, :o, :now, :now)")
                .param("n", r.get("name")).param("e", r.filled("equipment") && !r.get("equipment").isEmpty() ? r.get("equipment") : null, java.sql.Types.VARCHAR)
                .param("p", r.get("part")).param("o", exerciseOrder(r)).param("now", now).update(keys);
        return show("exercises", String.valueOf(keys.getKey().longValue()), "Exercise", true, this::exercises);
    }

    @org.springframework.web.bind.annotation.RequestMapping(value = "/api/admin/exercises/{id}", method = {org.springframework.web.bind.annotation.RequestMethod.PATCH, org.springframework.web.bind.annotation.RequestMethod.PUT})
    Map<String, Object> exerciseUpdate(@PathVariable("id") String idText, @RequestBody(required = false) Map<String, Object> body) {
        Map<String, Object> exercise = find("exercises", idText, "Exercise");
        Rules r = exerciseRules(body == null ? Map.of() : body);
        long id = id(exercise.get("id"));
        String equipment = r.filled("equipment") && !r.get("equipment").isEmpty() ? r.get("equipment") : null;
        jdbc.sql("update exercises set updated_at = if(name <=> :n and equipment <=> :e and part <=> :p and `order` <=> :o, updated_at, :now), name = :n, equipment = :e, part = :p, `order` = :o where id = :id")
                .param("n", r.get("name")).param("e", equipment, java.sql.Types.VARCHAR).param("p", r.get("part"))
                .param("o", r.filled("order") ? exerciseOrder(r) : jdbc.sql("select coalesce(max(`order`), 0) + 1 from exercises where deleted_at is null").query(Long.class).single())
                .param("now", LocalDateTime.now(Dates.SEOUL).withNano(0)).param("id", id).update();
        return show("exercises", String.valueOf(id), "Exercise", true, this::exercises);
    }

    @DeleteMapping("/api/admin/exercises")
    Map<String, Object> exerciseDestroy(@RequestBody(required = false) Map<String, Object> body) {
        return softDelete("exercises", body);
    }

    // ---- 체크인 쓰기 (PHP Admin\\CheckInController update, destroy) ----

    /** User::refreshGrowth — xp 는 경험치 내역 합, 출석 횟수는 모든 센터의 오늘까지 출석 날짜 수 */
    private void refreshGrowth(Collection<Long> userIds) {
        LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
        for (Long userId : userIds) {
            if (userId == null) {
                continue;
            }
            long xp = jdbc.sql("select coalesce(sum(xp), 0) from xp_histories where user_id = :u").param("u", userId).query(Long.class).single();
            long days = jdbc.sql("select count(distinct checked_in_on) from check_ins where checked_in_on <= :today and center_user_id in (select id from center_users where user_id = :u)")
                    .param("today", now.toLocalDate()).param("u", userId).query(Long.class).single();
            // 개인정보를 지운 계정(PHP isPersonalInfoErased)은 남아 있는 헬스장 출석 기록으로 다시 세지 않는다
            jdbc.sql("update users set updated_at = if(xp <=> :xp and attendance_count <=> :d, updated_at, :now), xp = :xp, attendance_count = :d where id = :u"
                    + " and not (deleted_at is not null and deleted_at <= :cutoff and name = '알 수 없음')")
                    .param("xp", xp).param("d", days).param("now", now).param("u", userId).param("cutoff", now.minusDays(7)).update();
        }
    }

    @org.springframework.web.bind.annotation.RequestMapping(value = "/api/admin/check-ins/{id}", method = {org.springframework.web.bind.annotation.RequestMethod.PATCH, org.springframework.web.bind.annotation.RequestMethod.PUT})
    Map<String, Object> checkInUpdate(@PathVariable("id") String idText, @RequestBody(required = false) Map<String, Object> body) {
        List<Map<String, Object>> found = idText.matches("\\d{1,18}") ? jdbc.sql("select * from check_ins where id = :id").param("id", Long.parseLong(idText)).query().listOfRows() : List.of();
        if (found.isEmpty()) {
            throw new ModelNotFoundException("App\\Models\\CheckIn", idText);
        }
        Map<String, Object> checkIn = found.get(0);
        Rules r = Rules.ofBody(body == null ? Map.of() : body, Map.of("checked_in_at", "입장 시각", "checked_out_at", "퇴장 시각"));
        r.required("checked_in_at").date("checked_in_at");
        r.date("checked_out_at").afterOrEqual("checked_out_at", "checked_in_at");
        if (!r.hasError("checked_in_at") && !r.hasError("checked_out_at") && r.filled("checked_out_at") && !r.get("checked_out_at").isEmpty()
                && AdminTrainerController.verifiedAt(r.get("checked_out_at")).isBefore(AdminTrainerController.verifiedAt(r.get("checked_in_at")))) {
            r.addErrorAlso("checked_out_at", r.name("checked_out_at"), ":attribute(은)는 " + r.name("checked_in_at") + "보다 이후거나 같아야 합니다.");
        }
        r.validate();
        long id = id(checkIn.get("id"));
        long centerUserId = id(checkIn.get("center_user_id"));
        LocalDateTime in = AdminTrainerController.verifiedAt(r.get("checked_in_at"));
        LocalDateTime out = r.filled("checked_out_at") && !r.get("checked_out_at").isEmpty() ? AdminTrainerController.verifiedAt(r.get("checked_out_at")) : null;
        LocalDateTime oldOut = (LocalDateTime) checkIn.get("checked_out_at");
        java.time.format.DateTimeFormatter minute = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
        boolean kept = out != null && oldOut != null && out.format(minute).equals(oldOut.format(minute));
        if (jdbc.sql("select count(*) from check_ins where center_user_id = :cu and checked_in_on = :d and id != :id").param("cu", centerUserId).param("d", in.toLocalDate()).param("id", id).query(Long.class).single() > 0) {
            throw new kr.co.prot.api.common.FailedException("그날 출석 기록이 이미 있습니다.");
        }
        int auto = kept && asInt(checkIn.get("is_auto_checked_out")) == 1 ? 1 : 0;
        jdbc.sql("update check_ins set updated_at = if(checked_in_at <=> :i and checked_out_at <=> :o and is_auto_checked_out <=> :a and checked_in_on <=> :d, updated_at, :now), checked_in_at = :i, checked_out_at = :o, is_auto_checked_out = :a, checked_in_on = :d where id = :id")
                .param("i", in).param("o", out, java.sql.Types.TIMESTAMP).param("a", auto).param("d", in.toLocalDate()).param("now", LocalDateTime.now(Dates.SEOUL).withNano(0)).param("id", id).update();
        refreshGrowth(jdbc.sql("select user_id from center_users where id = :cu").param("cu", centerUserId).query((rs, n) -> rs.getObject(1) == null ? null : rs.getLong(1)).list());
        return show("check_ins", String.valueOf(id), "CheckIn", false, this::checkIns);
    }

    @org.springframework.web.bind.annotation.DeleteMapping("/api/admin/check-ins")
    Map<String, Object> checkInDestroy(@RequestBody(required = false) Map<String, Object> body) {
        List<Long> ids = validateIds(body);
        List<Long> users = ids.isEmpty() ? List.of() : jdbc.sql("select distinct user_id from center_users where id in (select center_user_id from check_ins where id in (:ids))")
                .param("ids", ids).query((rs, n) -> rs.getObject(1) == null ? null : rs.getLong(1)).list();
        jdbc.sql("delete from check_ins where id in (:ids)").param("ids", ids).update();
        refreshGrowth(users);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", true);
        out.put("data", null);
        out.put("message", "성공적으로 처리되었습니다.");
        return out;
    }
}
