package kr.co.prot.api.admin;

import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.ModelNotFoundException;
import kr.co.prot.api.common.Paginator;
import kr.co.prot.api.common.Rules;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\Admin\CenterTrainerController, CenterUserController, MembershipController, PtTicketController 의 index, show */
@RestController
public class AdminMemberController {

    private static final Map<String, String> ATTRS = Map.ofEntries(
            Map.entry("per_page", "페이지 크기"), Map.entry("word", "검색어"), Map.entry("status", "상태"), Map.entry("started_at", "시작일"),
            Map.entry("ended_at", "종료일"), Map.entry("order_by", "정렬 기준"), Map.entry("order_direction", "정렬 방향"));
    private static final String USED = "(select count(*) from lessons l where l.pt_ticket_id = t.id and (l.status != 'CANCELED' or l.is_late_canceled = 1))";

    private final JdbcClient jdbc;
    private final AdminCenterController centers;
    private final AdminAccountController accounts;

    public AdminMemberController(JdbcClient jdbc, AdminCenterController centers, AdminAccountController accounts) {
        this.jdbc = jdbc;
        this.centers = centers;
        this.accounts = accounts;
    }

    // ---- 공통 ----

    private Rules rules(Map<String, String> params, List<String> orders) {
        return new Rules(params, ATTRS).integerBetween("center_id", Integer.MIN_VALUE, Integer.MAX_VALUE).integerBetween("center_user_id", Integer.MIN_VALUE, Integer.MAX_VALUE)
                .integerBetween("trainer_id", Integer.MIN_VALUE, Integer.MAX_VALUE).in("status", List.of("ACTIVE", "ON_LEAVE", "RESIGNED"))
                .string("word", 50).date("started_at").date("ended_at").afterOrEqual("ended_at", "started_at")
                .in("order_by", orders).in("order_direction", List.of("asc", "desc")).integerBetween("page", 1, Integer.MAX_VALUE).integerBetween("per_page", 1, Integer.MAX_VALUE);
    }

    private static LocalDate day(String v) {
        String[] p = v.substring(0, Math.min(10, v.length())).split("-");
        return LocalDate.of(Integer.parseInt(p[0]), Integer.parseInt(p[1]), Integer.parseInt(p[2]));
    }

    private static String order(Rules rules) {
        if (!rules.filled("order_by")) {
            return " order by t.created_at desc, t.id desc";
        }
        String dir = "asc".equals(rules.get("order_direction")) ? "asc" : "desc";
        String col = rules.get("order_by");
        return " order by t." + col + " " + dir + ("id".equals(col) ? "" : ", t.id " + dir);
    }

    private Map<String, Object> page(String table, String where, Map<String, Object> bind, Rules rules, Map<String, String> params, HttpServletRequest request, java.util.function.Function<List<Map<String, Object>>, List<Map<String, Object>>> render, String select) {
        int perPage = rules.filled("per_page") ? Integer.parseInt(rules.get("per_page")) : 10;
        int page = Paginator.pageOf(params.get("page"));
        long total = jdbc.sql("select count(*) from " + table + " t" + where).params(bind).query(Long.class).single();
        List<Map<String, Object>> rows = jdbc.sql("select " + select + " from " + table + " t" + where + order(rules) + " limit :limit offset :offset").params(bind)
                .param("limit", perPage).param("offset", (long) (page - 1) * perPage).query().listOfRows();
        return Paginator.of(render.apply(rows), total, page, perPage, request.getRequestURL().toString());
    }

    private Map<String, Object> one(String table, String idText, String model, boolean withTrashed, java.util.function.Function<List<Map<String, Object>>, List<Map<String, Object>>> render, String select) {
        List<Map<String, Object>> found = idText.matches("\\d{1,18}")
                ? jdbc.sql("select " + select + " from " + table + " t where t.id = :id" + (withTrashed ? "" : " and t.deleted_at is null")).param("id", Long.parseLong(idText)).query().listOfRows() : List.of();
        if (found.isEmpty()) {
            throw new ModelNotFoundException("App\\Models\\" + model, idText);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", render.apply(found).get(0));
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }

    private static Long id(Object v) {
        return v == null ? null : ((Number) v).longValue();
    }

    private static Object ts(Object v) {
        return v instanceof java.sql.Timestamp t ? t.toLocalDateTime() : v;
    }

    // 명부 행 (관리자 경로): 이름, 연락처는 가리고 이메일은 없다. withUser 이면 회원 계정을 싣는다
    private Map<Long, Map<String, Object>> members(List<Long> ids) {
        Map<Long, Map<String, Object>> out = new HashMap<>();
        if (ids.isEmpty()) {
            return out;
        }
        for (Map<String, Object> r : jdbc.sql("select * from center_users where id in (:ids)").param("ids", ids).query().listOfRows()) {
            out.put(id(r.get("id")), member(r));
        }
        return out;
    }

    private Map<String, Object> member(Map<String, Object> r) {
        String name = (String) r.get("name");
        String contact = (String) r.get("contact");
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id(r.get("id")));
        m.put("center_id", id(r.get("center_id")));
        m.put("user_id", id(r.get("user_id")));
        m.put("name", name != null && !"알 수 없음".equals(name) ? AdminAccountController.maskName(name) : name);
        m.put("contact", contact == null ? null : AdminAccountController.maskContact(contact));
        m.put("joined_on", Dates.plain(r.get("joined_on")));
        m.put("created_at", Dates.isoUtc(Dates.plain(ts(r.get("created_at")))));
        return m;
    }

    // ---- 센터 트레이너 ----

    private List<Map<String, Object>> centerTrainers(List<Map<String, Object>> rows) {
        Map<Long, Map<String, Object>> trainers = accounts.nested("trainer", rows.stream().map(r -> id(r.get("trainer_id"))).distinct().toList(), false);
        Map<Long, Map<String, Object>> cache = new HashMap<>();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id(r.get("id")));
            m.put("center_id", id(r.get("center_id")));
            m.put("trainer_id", id(r.get("trainer_id")));
            m.put("status", r.get("status"));
            m.put("joined_on", Dates.plain(r.get("joined_on")));
            m.put("trainer", trainers.get(id(r.get("trainer_id"))));
            m.put("center", cache.computeIfAbsent(id(r.get("center_id")), centers::embedded));
            out.add(m);
        }
        return out;
    }

    @GetMapping("/api/admin/center-trainers")
    Map<String, Object> centerTrainerIndex(@RequestParam Map<String, String> params, HttpServletRequest request) {
        Rules rules = rules(params, List.of("id", "joined_on"));
        rules.validate();
        Map<String, Object> bind = new HashMap<>();
        String where = " where 1 = 1";
        if (rules.filled("center_id")) {
            where += " and t.center_id = :c";
            bind.put("c", Long.parseLong(rules.get("center_id").trim()));
        }
        if (rules.filled("status")) {
            where += " and t.status = :s";
            bind.put("s", rules.get("status"));
        }
        return page("center_trainers", where, bind, rules, params, request, this::centerTrainers, "t.*");
    }

    @GetMapping("/api/admin/center-trainers/{id}")
    Map<String, Object> centerTrainerShow(@PathVariable("id") String id) {
        return one("center_trainers", id, "CenterTrainer", true, this::centerTrainers, "t.*");
    }

    // ---- 센터 회원 ----

    private List<Map<String, Object>> centerUsers(List<Map<String, Object>> rows, boolean withUser) {
        Map<Long, Map<String, Object>> users = withUser ? accounts.nested("user", rows.stream().filter(r -> r.get("user_id") != null).map(r -> id(r.get("user_id"))).distinct().toList(), true) : Map.of();
        Map<Long, Map<String, Object>> cache = new HashMap<>();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> m = member(r);
            if (withUser) {
                m.put("user", r.get("user_id") == null ? null : users.get(id(r.get("user_id"))));
            }
            m.put("center", cache.computeIfAbsent(id(r.get("center_id")), centers::embedded));
            out.add(m);
        }
        return out;
    }

    @GetMapping("/api/admin/center-users")
    Map<String, Object> centerUserIndex(@RequestParam Map<String, String> params, HttpServletRequest request) {
        Rules rules = rules(params, List.of("id", "name", "joined_on"));
        rules.validate();
        Map<String, Object> bind = new HashMap<>();
        String where = " where t.deleted_at is null";
        if (rules.filled("center_id")) {
            where += " and t.center_id = :c";
            bind.put("c", Long.parseLong(rules.get("center_id").trim()));
        }
        if (rules.filled("word")) {
            String contactWord = rules.get("word").replaceAll("[\\s-]+", "");
            where += " and (t.name = :word" + (contactWord.isEmpty() ? "" : " or t.contact = :contact") + ")";
            bind.put("word", rules.get("word"));
            if (!contactWord.isEmpty()) {
                bind.put("contact", contactWord);
            }
        }
        if (rules.filled("started_at")) {
            where += " and t.joined_on >= :from";
            bind.put("from", day(rules.get("started_at")));
        }
        if (rules.filled("ended_at")) {
            where += " and t.joined_on <= :to";
            bind.put("to", day(rules.get("ended_at")));
        }
        return page("center_users", where, bind, rules, params, request, rows -> centerUsers(rows, false), "t.*");
    }

    @GetMapping("/api/admin/center-users/{id}")
    Map<String, Object> centerUserShow(@PathVariable("id") String id) {
        return one("center_users", id, "CenterUser", true, rows -> centerUsers(rows, true), "t.*");
    }

    // ---- 회원권 ----

    private List<Map<String, Object>> memberships(List<Map<String, Object>> rows) {
        Map<Long, Map<String, Object>> cu = members(rows.stream().map(r -> id(r.get("center_user_id"))).distinct().toList());
        Map<Long, Map<String, Object>> cache = new HashMap<>();
        LocalDate today = LocalDate.now(Dates.SEOUL);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            LocalDate started = ((java.sql.Date) r.get("started_on")).toLocalDate();
            LocalDate ended = ((java.sql.Date) r.get("ended_on")).toLocalDate();
            boolean refunded = r.get("refunded_at") != null;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id(r.get("id")));
            m.put("center_user_id", id(r.get("center_user_id")));
            m.put("name", r.get("name"));
            m.put("months", ((Number) r.get("months")).intValue());
            m.put("price", ((Number) r.get("price")).longValue());
            m.put("started_on", started.toString());
            m.put("ended_on", ended.toString());
            m.put("refunded_at", Dates.plain(ts(r.get("refunded_at"))));
            m.put("remaining_days", ChronoUnit.DAYS.between(today, ended));
            m.put("is_active", !refunded && !started.isAfter(today) && !ended.isBefore(today) ? 1 : 0);
            m.put("center", cache.computeIfAbsent(id(r.get("center_id")), centers::embedded));
            m.put("center_user", cu.get(id(r.get("center_user_id"))));
            out.add(m);
        }
        return out;
    }

    @GetMapping("/api/admin/memberships")
    Map<String, Object> membershipIndex(@RequestParam Map<String, String> params, HttpServletRequest request) {
        Rules rules = rules(params, List.of("id", "started_on", "ended_on"));
        rules.validate();
        Map<String, Object> bind = new HashMap<>();
        String where = " where t.deleted_at is null" + common(rules, bind, "t.ended_on");
        return page("memberships", where, bind, rules, params, request, this::memberships, "t.*");
    }

    @GetMapping("/api/admin/memberships/{id}")
    Map<String, Object> membershipShow(@PathVariable("id") String id) {
        return one("memberships", id, "Membership", false, this::memberships, "t.*");
    }

    private String common(Rules rules, Map<String, Object> bind, String dateColumn) {
        String where = "";
        if (rules.filled("center_id")) {
            where += " and t.center_id = :c";
            bind.put("c", Long.parseLong(rules.get("center_id").trim()));
        }
        if (rules.filled("center_user_id")) {
            where += " and t.center_user_id = :cu";
            bind.put("cu", Long.parseLong(rules.get("center_user_id").trim()));
        }
        if (rules.filled("trainer_id")) {
            where += " and t.trainer_id = :tr";
            bind.put("tr", Long.parseLong(rules.get("trainer_id").trim()));
        }
        if (rules.filled("started_at")) {
            where += " and " + dateColumn + " >= :from";
            bind.put("from", day(rules.get("started_at")));
        }
        if (rules.filled("ended_at")) {
            where += " and " + dateColumn + " <= :to";
            bind.put("to", day(rules.get("ended_at")));
        }
        return where;
    }

    // ---- PT 이용권 ----

    private List<Map<String, Object>> ptTickets(List<Map<String, Object>> rows) {
        Map<Long, Map<String, Object>> cu = members(rows.stream().map(r -> id(r.get("center_user_id"))).distinct().toList());
        Map<Long, Map<String, Object>> trainers = accounts.nested("trainer", rows.stream().map(r -> id(r.get("trainer_id"))).distinct().toList(), false);
        Map<Long, Map<String, Object>> cache = new HashMap<>();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            int lessons = ((Number) r.get("lesson_count")).intValue();
            int used = ((Number) r.get("used_count")).intValue();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id(r.get("id")));
            m.put("center_user_id", id(r.get("center_user_id")));
            m.put("trainer_id", id(r.get("trainer_id")));
            m.put("name", r.get("name"));
            m.put("type", r.get("type"));
            m.put("lesson_count", lessons);
            m.put("lesson_minutes", ((Number) r.get("lesson_minutes")).intValue());
            m.put("price", ((Number) r.get("price")).longValue());
            m.put("started_on", ((java.sql.Date) r.get("started_on")).toLocalDate().toString());
            m.put("expired_on", ((java.sql.Date) r.get("expired_on")).toLocalDate().toString());
            m.put("refunded_at", Dates.plain(ts(r.get("refunded_at"))));
            m.put("used_count", used);
            m.put("remaining_count", lessons - used);
            m.put("trainer", trainers.get(id(r.get("trainer_id"))));
            m.put("center_user", cu.get(id(r.get("center_user_id"))));
            m.put("center", cache.computeIfAbsent(id(r.get("center_id")), centers::embedded));
            out.add(m);
        }
        return out;
    }

    @GetMapping("/api/admin/pt-tickets")
    Map<String, Object> ptTicketIndex(@RequestParam Map<String, String> params, HttpServletRequest request) {
        Rules rules = rules(params, List.of("id", "started_on", "expired_on"));
        rules.validate();
        Map<String, Object> bind = new HashMap<>();
        String where = " where t.deleted_at is null" + common(rules, bind, "t.expired_on");
        return page("pt_tickets", where, bind, rules, params, request, this::ptTickets, "t.*, " + USED + " as used_count");
    }

    @GetMapping("/api/admin/pt-tickets/{id}")
    Map<String, Object> ptTicketShow(@PathVariable("id") String id) {
        return one("pt_tickets", id, "PtTicket", false, this::ptTickets, "t.*, " + USED + " as used_count");
    }
}
