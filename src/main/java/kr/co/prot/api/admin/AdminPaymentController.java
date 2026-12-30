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
import kr.co.prot.api.owner.OwnerPaymentView;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\\Admin\\PaymentController, SubscriptionPaymentController, AdminController, AdminAccessLogController 의 index, show (환불, 등록, 수정은 PHP) */
@RestController
public class AdminPaymentController {

    private static final Map<String, String> ATTRS = Map.ofEntries(
            Map.entry("per_page", "페이지 크기"), Map.entry("word", "검색어"), Map.entry("status", "상태"), Map.entry("method", "method"), Map.entry("started_at", "시작일"),
            Map.entry("ended_at", "종료일"), Map.entry("order_by", "정렬 기준"), Map.entry("order_direction", "정렬 방향"), Map.entry("role", "역할"), Map.entry("target_type", "열람 대상"));

    private final JdbcClient jdbc;
    private final AdminCenterController centers;

    public AdminPaymentController(JdbcClient jdbc, AdminCenterController centers) {
        this.jdbc = jdbc;
        this.centers = centers;
    }

    private static long id(Object v) {
        return ((Number) v).longValue();
    }

    private static Object ts(Object v) {
        return v instanceof java.sql.Timestamp t ? t.toLocalDateTime() : v;
    }

    private Rules tail(Rules r, List<String> orders) {
        return r.in("order_by", orders).in("order_direction", List.of("asc", "desc")).integerBetween("page", 1, Integer.MAX_VALUE).integerBetween("per_page", 1, Integer.MAX_VALUE);
    }

    private Map<String, Object> list(String select, String table, String where, Map<String, Object> bind, Rules rules, Map<String, String> params, HttpServletRequest request,
            String defaultOrder, Function<List<Map<String, Object>>, List<Map<String, Object>>> render) {
        String order = defaultOrder;
        if (rules.filled("order_by")) {
            String dir = "asc".equals(rules.get("order_direction")) ? "asc" : "desc";
            String col = rules.get("order_by");
            order = " order by t.`" + col + "` " + dir + ("id".equals(col) ? "" : ", t.id " + dir);
        }
        int perPage = rules.filled("per_page") ? Integer.parseInt(rules.get("per_page")) : 10;
        int page = Paginator.pageOf(params.get("page"));
        long total = jdbc.sql("select count(*) from " + table + where).params(bind).query(Long.class).single();
        List<Map<String, Object>> rows = jdbc.sql("select " + select + " from " + table + where + order + " limit :limit offset :offset").params(bind)
                .param("limit", perPage).param("offset", (long) (page - 1) * perPage).query().listOfRows();
        return Paginator.of(render.apply(rows), total, page, perPage, request.getRequestURL().toString());
    }

    private Map<String, Object> show(String select, String table, String idText, String model, boolean soft, Function<List<Map<String, Object>>, List<Map<String, Object>>> render) {
        List<Map<String, Object>> found = idText.matches("\\d{1,18}")
                ? jdbc.sql("select " + select + " from " + table + " where t.id = :id" + (soft ? " and t.deleted_at is null" : "")).param("id", Long.parseLong(idText)).query().listOfRows() : List.of();
        if (found.isEmpty()) {
            throw new ModelNotFoundException("App\\Models\\" + model, idText);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", render.apply(found).get(0));
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }

    private void period(Rules rules, Map<String, Object> bind, StringBuilder w, String column) {
        if (rules.filled("started_at")) {
            w.append(" and t.").append(column).append(" >= :from");
            bind.put("from", AdminMemberController.day(rules.get("started_at")).atStartOfDay());
        }
        if (rules.filled("ended_at")) {
            w.append(" and t.").append(column).append(" <= :to");
            bind.put("to", AdminMemberController.day(rules.get("ended_at")).atTime(23, 59, 59));
        }
    }

    // ---- 결제 ----

    private static final String PAY_FROM = "payments t left join pt_bookings b on b.id = t.pt_booking_id";

    private List<Map<String, Object>> payments(List<Map<String, Object>> rows) {
        Map<Long, Map<String, Object>> cache = new HashMap<>();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> m = new LinkedHashMap<>();
            for (Map.Entry<String, Object> e : OwnerPaymentView.of(r).entrySet()) {
                if (!"center_user_id".equals(e.getKey()) && !"trainer_id".equals(e.getKey())) {
                    m.put(e.getKey(), e.getValue());
                }
            }
            m.put("toss_order_id", r.get("toss_order_id"));
            m.put("center", cache.computeIfAbsent(id(r.get("center_id")), centers::embedded));
            out.add(m);
        }
        return out;
    }

    @GetMapping("/api/admin/payments")
    Map<String, Object> paymentIndex(@RequestParam Map<String, String> params, HttpServletRequest request) {
        Rules rules = tail(new Rules(params, ATTRS).integerBetween("center_id", Integer.MIN_VALUE, Integer.MAX_VALUE).in("status", List.of("PAID", "REFUNDED"))
                .in("method", List.of("CARD", "CASH", "TRANSFER", "EASY_PAY")).date("started_at").date("ended_at").afterOrEqual("ended_at", "started_at"), List.of("id", "amount", "paid_at"));
        rules.validate();
        Map<String, Object> bind = new HashMap<>();
        StringBuilder w = new StringBuilder(" where 1 = 1");
        if (rules.filled("center_id")) {
            w.append(" and t.center_id = :c");
            bind.put("c", Long.parseLong(rules.get("center_id").trim()));
        }
        for (String f : List.of("status", "method")) {
            if (rules.filled(f)) {
                w.append(" and t.").append(f).append(" = :").append(f);
                bind.put(f, rules.get(f));
            }
        }
        period(rules, bind, w, "paid_at");
        return list("t.*, b.status as booking_status", PAY_FROM, w.toString(), bind, rules, params, request, " order by t.paid_at desc, t.id desc", this::payments);
    }

    @GetMapping("/api/admin/payments/{id}")
    Map<String, Object> paymentShow(@PathVariable("id") String id) {
        return show("t.*, b.status as booking_status", PAY_FROM, id, "Payment", false, this::payments);
    }

    // ---- 이용요금 결제 ----

    private List<Map<String, Object>> subscriptionPayments(List<Map<String, Object>> rows) {
        Map<Long, Map<String, Object>> cache = new HashMap<>();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> p : rows) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id(p.get("id")));
            m.put("status", p.get("status"));
            m.put("period_started_on", Dates.plain(p.get("period_started_on")));
            m.put("period_ended_on", Dates.plain(p.get("period_ended_on")));
            m.put("supply_amount", p.get("supply_amount"));
            m.put("tax_amount", p.get("tax_amount"));
            m.put("amount", p.get("amount"));
            m.put("card_company", p.get("card_company"));
            m.put("card_number", p.get("card_number"));
            m.put("receipt_url", p.get("receipt_url"));
            m.put("card_approval_number", p.get("card_approval_number"));
            m.put("failure_message", p.get("failure_message"));
            m.put("paid_at", Dates.plain(ts(p.get("paid_at"))));
            m.put("refund_amount", p.get("refund_amount"));
            m.put("refunded_at", Dates.plain(ts(p.get("refunded_at"))));
            m.put("created_at", Dates.isoUtc(Dates.plain(ts(p.get("created_at")))));
            m.put("order_id", p.get("order_id"));
            m.put("failure_code", p.get("failure_code"));
            m.put("is_scheduled", p.get("is_scheduled") instanceof Boolean b ? (b ? 1 : 0) : ((Number) p.get("is_scheduled")).intValue());
            m.put("refund_reason", p.get("refund_reason"));
            m.put("is_refundable", "PAID".equals(p.get("status")) ? 1 : 0);
            m.put("center", cache.computeIfAbsent(id(p.get("center_id")), centers::embedded));
            out.add(m);
        }
        return out;
    }

    private static final String SP_FROM = "subscription_payments t join center_subscriptions s on s.id = t.center_subscription_id";

    @GetMapping("/api/admin/subscription-payments")
    Map<String, Object> subscriptionPaymentIndex(@RequestParam Map<String, String> params, HttpServletRequest request) {
        Rules rules = tail(new Rules(params, ATTRS).integerBetween("center_id", Integer.MIN_VALUE, Integer.MAX_VALUE).in("status", List.of("CONFIRMING", "PAID", "FAILED", "REFUNDED"))
                .date("started_at").date("ended_at"), List.of("id", "amount", "paid_at", "created_at"));
        rules.validate();
        Map<String, Object> bind = new HashMap<>();
        StringBuilder w = new StringBuilder(" where 1 = 1");
        if (rules.filled("center_id")) {
            w.append(" and s.center_id = :c");
            bind.put("c", Long.parseLong(rules.get("center_id").trim()));
        }
        if (rules.filled("status")) {
            w.append(" and t.status = :status");
            bind.put("status", rules.get("status"));
        }
        period(rules, bind, w, "created_at");
        return list("t.*, s.center_id", SP_FROM, w.toString(), bind, rules, params, request, " order by t.created_at desc, t.id desc", this::subscriptionPayments);
    }

    @GetMapping("/api/admin/subscription-payments/{id}")
    Map<String, Object> subscriptionPaymentShow(@PathVariable("id") String id) {
        return show("t.*, s.center_id", SP_FROM, id, "SubscriptionPayment", false, this::subscriptionPayments);
    }

    // ---- 관리자 계정 ----

    @GetMapping("/api/admin/admins")
    Map<String, Object> adminIndex(@RequestParam Map<String, String> params, HttpServletRequest request) {
        Rules rules = tail(new Rules(params, ATTRS).in("role", List.of("SUPER", "GENERAL", "SETTLEMENT")).string("word", 500), List.of("id", "name", "created_at"));
        rules.validate();
        Map<String, Object> bind = new HashMap<>();
        StringBuilder w = new StringBuilder(" where t.deleted_at is null");
        if (rules.filled("role")) {
            w.append(" and t.role = :role");
            bind.put("role", rules.get("role"));
        }
        if (rules.filled("word")) {
            w.append(" and (t.name like :word or t.email like :word)");
            bind.put("word", "%" + rules.get("word") + "%");
        }
        return list("t.*", "admins t", w.toString(), bind, rules, params, request, " order by t.created_at desc, t.id desc", this::admins);
    }

    @GetMapping("/api/admin/admins/{id}")
    Map<String, Object> adminShow(@PathVariable("id") String id) {
        return show("t.*", "admins t", id, "Admin", true, this::admins);
    }

    private List<Map<String, Object>> admins(List<Map<String, Object>> rows) {
        Map<Long, Map<String, Object>> byId = AdminBoardController.admins(jdbc, rows.stream().map(r -> id(r.get("id"))).toList());
        return rows.stream().map(r -> byId.get(id(r.get("id")))).toList();
    }

    // ---- 접근 기록 ----

    @GetMapping("/api/admin/access-logs")
    Map<String, Object> accessLogIndex(@RequestParam Map<String, String> params, HttpServletRequest request) {
        Rules rules = tail(new Rules(params, ATTRS).integerBetween("admin_id", Integer.MIN_VALUE, Integer.MAX_VALUE).in("target_type", List.of("INQUIRY", "CONVERSATION"))
                .date("started_at").date("ended_at").afterOrEqual("ended_at", "started_at"), List.of("id", "created_at"));
        rules.validate();
        Map<String, Object> bind = new HashMap<>();
        StringBuilder w = new StringBuilder(" where 1 = 1");
        if (rules.filled("admin_id")) {
            w.append(" and t.admin_id = :a");
            bind.put("a", Long.parseLong(rules.get("admin_id").trim()));
        }
        if (rules.filled("target_type")) {
            w.append(" and t.target_type = :tt");
            bind.put("tt", rules.get("target_type"));
        }
        period(rules, bind, w, "created_at");
        return list("t.*", "admin_access_logs t", w.toString(), bind, rules, params, request, " order by t.created_at desc, t.id desc", rows -> {
            Map<Long, Map<String, Object>> admins = AdminBoardController.admins(jdbc, rows.stream().map(r -> id(r.get("admin_id"))).distinct().toList());
            List<Map<String, Object>> out = new ArrayList<>();
            for (Map<String, Object> r : rows) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", id(r.get("id")));
                m.put("admin_id", id(r.get("admin_id")));
                m.put("target_type", r.get("target_type"));
                m.put("target_id", id(r.get("target_id")));
                m.put("purpose", r.get("purpose"));
                m.put("reason", r.get("reason"));
                m.put("created_at", Dates.isoUtc(Dates.plain(ts(r.get("created_at")))));
                m.put("admin", admins.get(id(r.get("admin_id"))));
                out.add(m);
            }
            return out;
        });
    }
}
