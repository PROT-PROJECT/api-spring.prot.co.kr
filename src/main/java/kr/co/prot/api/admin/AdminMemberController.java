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

/** PHP Api\Admin\CenterTrainerController, CenterUserController, MembershipController, PtTicketController 의 index, show */
@RestController
public class AdminMemberController {

    private static final Map<String, String> ATTRS = Map.ofEntries(
            Map.entry("per_page", "페이지 크기"), Map.entry("word", "검색어"), Map.entry("status", "상태"), Map.entry("started_at", "시작일"),
            Map.entry("ended_at", "종료일"), Map.entry("order_by", "정렬 기준"), Map.entry("order_direction", "정렬 방향"));
    private static final String USED = "(select count(*) from lessons l where l.pt_ticket_id = t.id and (l.is_late_canceled = 1 or (l.status = 'COMPLETED' and (l.member_confirm_status is null or l.member_confirm_status in ('CONFIRMED', 'AUTO_CONFIRMED')))))";

    private final JdbcClient jdbc;
    private final AdminCenterController centers;
    private final AdminAccountController accounts;

    private final TransactionTemplate tx;

    private final kr.co.prot.api.trainer.CenterTrainerService membership;
    private final kr.co.prot.api.membership.MembershipBundles bundles;

    public AdminMemberController(JdbcClient jdbc, AdminCenterController centers, AdminAccountController accounts, TransactionTemplate tx, kr.co.prot.api.trainer.CenterTrainerService membership,
                                 kr.co.prot.api.membership.MembershipBundles bundles) {
        this.bundles = bundles;
        this.tx = tx;
        this.membership = membership;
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

    static LocalDate day(String v) {
        // 월, 일은 한 자리일 수 있다 (2027-1-1 10:00). 앞의 날짜 부분만 읽는다
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("^(\\d{4})-(\\d{1,2})-(\\d{1,2})").matcher(v);
        if (!m.find()) {
            throw new IllegalArgumentException("날짜를 읽지 못했습니다");
        }
        return LocalDate.of(Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)), Integer.parseInt(m.group(3)));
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
    Map<Long, Map<String, Object>> membersOf(List<Long> ids) {
        return membersOf(ids, true);
    }

    /** masked 가 false 이면 원문 열람 (이름, 연락처를 가리지 않는다) */
    Map<Long, Map<String, Object>> membersOf(List<Long> ids, boolean masked) {
        return membersOf(ids, masked, masked);
    }

    /** 이름과 연락처를 따로 가린다 (문의 원문 열람은 승인 없이도 이름은 보이고 연락처만 가린다) */
    Map<Long, Map<String, Object>> membersOf(List<Long> ids, boolean nameMasked, boolean contactMasked) {
        Map<Long, Map<String, Object>> out = new HashMap<>();
        if (ids.isEmpty()) {
            return out;
        }
        for (Map<String, Object> r : jdbc.sql("select * from center_users where id in (:ids)").param("ids", ids).query().listOfRows()) {
            out.put(id(r.get("id")), member(r, nameMasked, contactMasked));
        }
        return out;
    }

    private Map<String, Object> member(Map<String, Object> r, boolean nameMasked, boolean contactMasked) {
        String name = (String) r.get("name");
        String contact = (String) r.get("contact");
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id(r.get("id")));
        m.put("center_id", id(r.get("center_id")));
        m.put("user_id", id(r.get("user_id")));
        m.put("name", nameMasked && name != null && !"알 수 없음".equals(name) ? AdminAccountController.maskName(name) : name);
        m.put("contact", contactMasked && contact != null ? AdminAccountController.maskContact(contact) : contact);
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
            Map<String, Object> m = member(r, true, true);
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
        Map<Long, Map<String, Object>> cu = membersOf(rows.stream().map(r -> id(r.get("center_user_id"))).distinct().toList());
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
            m.put("bundle_id", r.get("bundle_id") == null ? null : ((Number) r.get("bundle_id")).longValue());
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
        String where = " where t.deleted_at is null" + common(rules, bind, "t.ended_on", false);
        return page("memberships", where, bind, rules, params, request, this::memberships, "t.*");
    }

    @GetMapping("/api/admin/memberships/{id}")
    Map<String, Object> membershipShow(@PathVariable("id") String id) {
        return one("memberships", id, "Membership", false, this::memberships, "t.*");
    }

    // hasTrainer: 그 표에 trainer_id 열이 있는지 (회원권에는 없어 PHP 는 trainer_id 를 무시한다)
    private String common(Rules rules, Map<String, Object> bind, String dateColumn, boolean hasTrainer) {
        String where = "";
        if (rules.filled("center_id")) {
            where += " and t.center_id = :c";
            bind.put("c", Long.parseLong(rules.get("center_id").trim()));
        }
        if (rules.filled("center_user_id")) {
            where += " and t.center_user_id = :cu";
            bind.put("cu", Long.parseLong(rules.get("center_user_id").trim()));
        }
        if (hasTrainer && rules.filled("trainer_id")) {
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
        Map<Long, Map<String, Object>> cu = membersOf(rows.stream().map(r -> id(r.get("center_user_id"))).distinct().toList());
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
        String where = " where t.deleted_at is null" + common(rules, bind, "t.expired_on", true);
        return page("pt_tickets", where, bind, rules, params, request, this::ptTickets, "t.*, " + USED + " as used_count");
    }

    @GetMapping("/api/admin/pt-tickets/{id}")
    Map<String, Object> ptTicketShow(@PathVariable("id") String id) {
        return one("pt_tickets", id, "PtTicket", false, this::ptTickets, "t.*, " + USED + " as used_count");
    }

    // ---- 쓰기 (PHP Admin\\MembershipController, PtTicketController 의 update, destroy) ----

    private Rules periodRules(Map<String, Object> in, String endField) {
        Map<String, String> p = new HashMap<>();
        for (String f : List.of("started_on", endField)) {
            if (in.get(f) != null) {
                p.put(f, String.valueOf(in.get(f)));
            }
        }
        Rules r = new Rules(p, Map.of());
        r.required("started_on").dateYmd("started_on");
        r.required(endField).dateYmd(endField);
        if (!r.hasError("started_on")) {
            r.afterOrEqual(endField, "started_on");
        }
        r.validate();
        return r;
    }

    private Map<String, Object> row(String table, String idText, String model) {
        return jdbc.sql("select * from " + table + " where id = :id and deleted_at is null").param("id", idText.matches("\\d{1,18}") ? Long.parseLong(idText) : -1L)
                .query().listOfRows().stream().findFirst().orElseThrow(() -> new ModelNotFoundException("App\\Models\\" + model, idText));
    }

    private Map<String, Object> done() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", true);
        out.put("data", null);
        out.put("message", "성공적으로 처리되었습니다.");
        return out;
    }

    private void softDelete(String table, List<Long> ids) {
        if (ids.isEmpty()) {
            return;
        }
        jdbc.sql("update " + table + " set deleted_at = :now, updated_at = :now where id in (:ids) and deleted_at is null")
                .param("now", LocalDateTime.now(Dates.SEOUL).withNano(0)).param("ids", ids).update();
    }

    @RequestMapping(value = "/api/admin/memberships/{id}", method = {RequestMethod.PATCH, RequestMethod.PUT})
    Map<String, Object> membershipUpdate(@PathVariable("id") String idText, @RequestBody(required = false) Map<String, Object> body) {
        Map<String, Object> m = row("memberships", idText, "Membership");
        Rules r = periodRules(body == null ? Map.of() : body, "ended_on");
        // 통합 회원권이면 같은 묶음의 회원권도 같은 기간으로 바꾼다 (한 문장으로 id 순)
        jdbc.sql("update memberships set updated_at = if(started_on <=> :s and ended_on <=> :e, updated_at, :now), started_on = :s, ended_on = :e where id in (:ids)")
                .param("s", r.get("started_on")).param("e", r.get("ended_on")).param("now", LocalDateTime.now(Dates.SEOUL).withNano(0)).param("ids", bundles.withBundles(List.of(id(m.get("id"))))).update();
        return one("memberships", String.valueOf(id(m.get("id"))), "Membership", false, this::memberships, "t.*");
    }

    @DeleteMapping("/api/admin/memberships")
    Map<String, Object> membershipDestroy(@RequestBody(required = false) Map<String, Object> body) {
        // 통합 회원권이면 같은 묶음의 회원권도 같이 지운다
        softDelete("memberships", bundles.withBundles(AdminCatalogController.validateIds(body)));
        return done();
    }

    @RequestMapping(value = "/api/admin/pt-tickets/{id}", method = {RequestMethod.PATCH, RequestMethod.PUT})
    Map<String, Object> ptTicketUpdate(@PathVariable("id") String idText, @RequestBody(required = false) Map<String, Object> body) {
        Map<String, Object> t = row("pt_tickets", idText, "PtTicket");
        Rules r = periodRules(body == null ? Map.of() : body, "expired_on");
        long id = id(t.get("id"));
        String rejected = tx.execute(st -> {
            jdbc.sql("select id from pt_tickets where id = :id for update").param("id", id).query().listOfRows();
            Long outside = jdbc.sql("select count(*) from lessons where pt_ticket_id = :id and status in ('SCHEDULED', 'IN_PROGRESS') and (scheduled_started_at < :s or scheduled_started_at > :e)")
                    .param("id", id).param("s", r.get("started_on") + " 00:00:00").param("e", r.get("expired_on") + " 23:59:59").query(Long.class).single();
            if (outside > 0) {
                return "기간 밖에 예정된 수업이 있어 기간을 바꿀 수 없습니다.";
            }
            jdbc.sql("update pt_tickets set updated_at = if(started_on <=> :s and expired_on <=> :e, updated_at, :now), started_on = :s, expired_on = :e where id = :id")
                    .param("s", r.get("started_on")).param("e", r.get("expired_on")).param("now", LocalDateTime.now(Dates.SEOUL).withNano(0)).param("id", id).update();
            return null;
        });
        if (rejected != null) {
            throw new FailedException(rejected);
        }
        return one("pt_tickets", String.valueOf(id), "PtTicket", false, this::ptTickets, "t.*, " + USED + " as used_count");
    }

    @DeleteMapping("/api/admin/pt-tickets")
    Map<String, Object> ptTicketDestroy(@RequestBody(required = false) Map<String, Object> body) {
        List<Long> ids = AdminCatalogController.validateIds(body);
        String rejected = tx.execute(st -> {
            List<Long> found = jdbc.sql("select id from pt_tickets where id in (:ids) and deleted_at is null order by id for update").param("ids", ids).query(Long.class).list();
            if (!found.isEmpty() && jdbc.sql("select count(*) from lessons where pt_ticket_id in (:ids) and status in ('SCHEDULED', 'IN_PROGRESS')").param("ids", found).query(Long.class).single() > 0) {
                return "예정된 수업이 있는 이용권은 삭제할 수 없습니다.";
            }
            softDelete("pt_tickets", found);
            return null;
        });
        if (rejected != null) {
            throw new FailedException(rejected);
        }
        return done();
    }

    @RequestMapping(value = "/api/admin/center-trainers/{id}", method = {RequestMethod.PATCH, RequestMethod.PUT})
    Map<String, Object> centerTrainerUpdate(@PathVariable("id") String idText, @RequestBody(required = false) Map<String, Object> body) {
        Map<String, Object> ct = jdbc.sql("select * from center_trainers where id = :id").param("id", idText.matches("\\d{1,18}") ? Long.parseLong(idText) : -1L)
                .query().listOfRows().stream().findFirst().orElseThrow(() -> new ModelNotFoundException("App\\Models\\CenterTrainer", idText));
        Rules r = Rules.ofBody(body == null ? Map.of() : body, Map.of("status", "상태", "joined_on", "입사일"));
        r.required("status").in("status", List.of("ACTIVE", "ON_LEAVE", "RESIGNED"));
        r.required("joined_on").date("joined_on");
        r.validate();
        long id = id(ct.get("id"));
        long trainerId = id(ct.get("trainer_id"));
        String rejected = tx.execute(st -> {
            jdbc.sql("select id from trainers where id = :id for update").param("id", trainerId).query().listOfRows();
            Map<String, Object> fresh = membership.row(id);
            if ("RESIGNED".equals(fresh.get("status")) && !"RESIGNED".equals(r.get("status")) && fresh.get("consent_withdrawn_at") != null) {
                return kr.co.prot.api.trainer.CenterTrainerService.CONSENT_WITHDRAWN;
            }
            boolean resigning = "RESIGNED".equals(r.get("status")) && !"RESIGNED".equals(fresh.get("status"));
            String message = resigning ? membership.resignRejectedMessage(id(fresh.get("center_id")), trainerId) : null;
            if (message != null) {
                return message;
            }
            jdbc.sql("update center_trainers set updated_at = if(status <=> :s and joined_on <=> :j, updated_at, :now), reactivated_at = if(status = 'RESIGNED' and :s <> 'RESIGNED', :now, reactivated_at), status = :s, joined_on = :j where id = :id")
                    .param("s", r.get("status")).param("j", AdminTrainerController.verifiedAt(r.get("joined_on")).toLocalDate()).param("now", LocalDateTime.now(Dates.SEOUL).withNano(0)).param("id", id).update();
            membership.reassignCurrentCenter(trainerId);
            return null;
        });
        if (rejected != null) {
            throw new FailedException(rejected);
        }
        return one("center_trainers", String.valueOf(id), "CenterTrainer", true, this::centerTrainers, "t.*");
    }

    @DeleteMapping("/api/admin/center-trainers")
    Map<String, Object> centerTrainerDestroy(@RequestBody(required = false) Map<String, Object> body) {
        List<Long> ids = AdminCatalogController.validateIds(body);
        // 트랜잭션의 첫 일반 SELECT 가 스냅샷을 잡으므로, 잠글 트레이너를 알아내는 조회는 트랜잭션 밖에서 하고 트레이너를 모두 잠근 뒤에 읽는다 (REPEATABLE READ)
        List<Map<String, Object>> rows = ids.isEmpty() ? List.of() : jdbc.sql("select id, trainer_id from center_trainers where id in (:ids) order by trainer_id, id").param("ids", ids).query().listOfRows();
        tx.executeWithoutResult(st -> {
            for (long trainerId : rows.stream().map(row -> id(row.get("trainer_id"))).distinct().toList()) {
                jdbc.sql("select id from trainers where id = :id for update").param("id", trainerId).query().listOfRows();
            }
            // 퇴사 기록을 지우면 트레이너가 가입 코드로 다시 소속될 수 있어 남긴다
            if (!ids.isEmpty() && !jdbc.sql("select id from center_trainers where id in (:ids) and status = 'RESIGNED' for update").param("ids", ids).query().listOfRows().isEmpty()) {
                throw new FailedException("퇴사 처리한 소속은 삭제할 수 없습니다. 다시 근무하게 하려면 상태를 바꿔주세요.");
            }
            for (Map<String, Object> row : rows) {
                long trainerId = id(row.get("trainer_id"));
                jdbc.sql("delete from center_trainers where id = :id").param("id", id(row.get("id"))).update();
                membership.reassignCurrentCenter(trainerId);
            }
        });
        return done();
    }

    @RequestMapping(value = "/api/admin/center-users/{id}", method = {RequestMethod.PATCH, RequestMethod.PUT})
    Map<String, Object> centerUserUpdate(@PathVariable("id") String idText, @RequestBody(required = false) Map<String, Object> body) {
        Map<String, Object> cu = row("center_users", idText, "CenterUser");
        Rules r = Rules.ofBody(body == null ? Map.of() : body, Map.of("joined_on", "가입일"));
        r.required("joined_on").dateYmd("joined_on");
        r.validate();
        jdbc.sql("update center_users set updated_at = if(joined_on <=> :j, updated_at, :now), joined_on = :j where id = :id")
                .param("j", r.get("joined_on")).param("now", LocalDateTime.now(Dates.SEOUL).withNano(0)).param("id", id(cu.get("id"))).update();
        return one("center_users", String.valueOf(id(cu.get("id"))), "CenterUser", true, rows -> centerUsers(rows, true), "t.*");
    }

    @DeleteMapping("/api/admin/center-users")
    Map<String, Object> centerUserDestroy(@RequestBody(required = false) Map<String, Object> body) {
        List<Long> ids = AdminCatalogController.validateIds(body);
        String rejected = tx.execute(st -> {
            List<Long> found = jdbc.sql("select id from center_users where id in (:ids) and deleted_at is null order by id for update").param("ids", ids).query(Long.class).list();
            if (!found.isEmpty() && jdbc.sql("select count(*) from lessons where center_user_id in (:ids) and status in ('SCHEDULED', 'IN_PROGRESS')").param("ids", found).query(Long.class).single() > 0) {
                return "예정된 수업이 있는 회원은 삭제할 수 없습니다.";
            }
            softDelete("center_users", found);
            return null;
        });
        if (rejected != null) {
            throw new FailedException(rejected);
        }
        return done();
    }
}
