package kr.co.prot.api.owner;

import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.auth.Account;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.ModelNotFoundException;
import kr.co.prot.api.common.Paginator;
import kr.co.prot.api.common.Rules;
import kr.co.prot.api.trainer.TrainerSummaries;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\Owner\PaymentController 의 summary, index, show (영수증 조회, 기록, 환불은 PHP) */
@RestController
public class OwnerPaymentController {

    private static final Map<String, String> ATTRS = Map.of("per_page", "페이지 크기", "started_at", "시작일", "ended_at", "종료일");

    private final JdbcClient jdbc;
    private final OwnerCenter ownerCenter;
    private final OwnerMemberView members;
    private final TrainerSummaries trainers;
    private final OwnerCenterView centerView;

    public OwnerPaymentController(JdbcClient jdbc, OwnerCenter ownerCenter, OwnerMemberView members, TrainerSummaries trainers, OwnerCenterView centerView) {
        this.jdbc = jdbc;
        this.ownerCenter = ownerCenter;
        this.members = members;
        this.trainers = trainers;
        this.centerView = centerView;
    }

    private static LocalDate day(String v) {
        String[] p = v.substring(0, Math.min(10, v.length())).split("-");
        return LocalDate.of(Integer.parseInt(p[0]), Integer.parseInt(p[1]), Integer.parseInt(p[2]));
    }

    private Rules periodRules(Map<String, String> params) {
        return new Rules(params, ATTRS).date("started_at").date("ended_at").afterOrEqual("ended_at", "started_at");
    }

    @GetMapping("/api/owner/payments/summary")
    Map<String, Object> summary(@RequestParam Map<String, String> params, HttpServletRequest request) {
        Rules rules = periodRules(params);
        rules.validate();
        long centerId = ownerCenter.currentOrFail(CurrentAccount.get().orElseThrow(), request.getHeader("X-Center-Id"));
        LocalDate today = LocalDate.now(Dates.SEOUL);
        LocalDate from = rules.filled("started_at") ? day(rules.get("started_at")) : today.withDayOfMonth(1);
        LocalDate to = rules.filled("ended_at") ? day(rules.get("ended_at")) : today;
        long sales = sum("amount", "paid_at", centerId, from, to, "");
        long previous = sum("amount", "paid_at", centerId, from.minusMonths(1), to.minusMonths(1), "");
        String single = " and pt_ticket_id in (select id from pt_tickets where lesson_count = 1)";
        String membership = " and membership_id is not null";
        String refunded = " and status = 'REFUNDED'";
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("started_at", from.toString());
        d.put("ended_at", to.toString());
        d.put("sales_amount", sales);
        d.put("sales_change_rate", previous == 0 ? null : (Object) (Math.round((sales - previous) / (double) previous * 1000) / 10.0));
        d.put("single_pt_amount", sum("amount", "paid_at", centerId, from, to, single));
        d.put("single_pt_count", count("paid_at", centerId, from, to, single));
        d.put("membership_amount", sum("amount", "paid_at", centerId, from, to, membership));
        d.put("membership_count", count("paid_at", centerId, from, to, membership));
        d.put("refund_amount", sum("refund_amount", "refunded_at", centerId, from, to, refunded));
        d.put("refund_count", count("refunded_at", centerId, from, to, refunded));
        return ok(d);
    }

    private long sum(String column, String time, long centerId, LocalDate from, LocalDate to, String extra) {
        return jdbc.sql("select coalesce(sum(" + column + "), 0) from payments where center_id = :c and " + time + " >= :f and " + time + " <= :t" + extra)
                .param("c", centerId).param("f", from.atStartOfDay()).param("t", to.atTime(23, 59, 59)).query(Long.class).single();
    }

    private long count(String time, long centerId, LocalDate from, LocalDate to, String extra) {
        return jdbc.sql("select count(*) from payments where center_id = :c and " + time + " >= :f and " + time + " <= :t" + extra)
                .param("c", centerId).param("f", from.atStartOfDay()).param("t", to.atTime(23, 59, 59)).query(Long.class).single();
    }

    @GetMapping("/api/owner/payments")
    Map<String, Object> index(@RequestParam Map<String, String> params, HttpServletRequest request) {
        Rules rules = periodRules(params).integerBetween("page", 1, Integer.MAX_VALUE).integerBetween("per_page", 1, Integer.MAX_VALUE);
        rules.validate();
        long centerId = ownerCenter.currentOrFail(CurrentAccount.get().orElseThrow(), request.getHeader("X-Center-Id"));
        Map<String, Object> bind = new HashMap<>();
        bind.put("c", centerId);
        String where = " from payments p where p.center_id = :c";
        if (rules.filled("started_at")) {
            where += " and p.paid_at >= :f";
            bind.put("f", day(rules.get("started_at")).atStartOfDay());
        }
        if (rules.filled("ended_at")) {
            where += " and p.paid_at <= :t";
            bind.put("t", day(rules.get("ended_at")).atTime(23, 59, 59));
        }
        int perPage = rules.filled("per_page") ? Integer.parseInt(rules.get("per_page")) : 10;
        int page = Paginator.pageOf(params.get("page"));
        long total = jdbc.sql("select count(*)" + where).params(bind).query(Long.class).single();
        List<Map<String, Object>> rows = jdbc.sql("select p.*, b.status as booking_status" + where.replace(" from payments p ", " from payments p left join pt_bookings b on b.id = p.pt_booking_id ") + " order by p.paid_at desc, p.id desc limit :limit offset :offset")
                .params(bind).param("limit", perPage).param("offset", (long) (page - 1) * perPage).query().listOfRows();
        List<Map<String, Object>> items = render(rows, false);
        // 해지, 환불 진행 기록이 몇 건 쌓였는지 (화면이 이 값이 있을 때 기록 메뉴를 보여 준다)
        Map<Long, Long> recordCounts = new HashMap<>();
        if (!items.isEmpty()) {
            for (Map<String, Object> c : jdbc.sql("select payment_id, count(*) as n from refund_records where payment_id in (:ids) group by payment_id")
                    .param("ids", items.stream().map(m -> ((Number) m.get("id")).longValue()).toList()).query().listOfRows()) {
                recordCounts.put(((Number) c.get("payment_id")).longValue(), ((Number) c.get("n")).longValue());
            }
        }
        for (Map<String, Object> item : items) {
            item.put("refund_record_count", recordCounts.getOrDefault(((Number) item.get("id")).longValue(), 0L));
        }
        return Paginator.of(items, total, page, perPage, request.getRequestURL().toString());
    }

    @GetMapping("/api/owner/payments/{id}")
    Map<String, Object> show(@PathVariable("id") String idText, HttpServletRequest request) {
        List<Map<String, Object>> found = idText.matches("\\d{1,18}")
                ? jdbc.sql("select p.*, b.status as booking_status from payments p left join pt_bookings b on b.id = p.pt_booking_id where p.id = :id").param("id", Long.parseLong(idText)).query().listOfRows() : List.of();
        if (found.isEmpty()) {
            throw new ModelNotFoundException("App\\Models\\Payment", idText);
        }
        Account owner = CurrentAccount.get().orElseThrow();
        long centerId = ownerCenter.currentOrFail(owner, request.getHeader("X-Center-Id"));
        Map<String, Object> row = found.get(0);
        if (((Number) row.get("center_id")).longValue() != centerId) {
            throw new FailedException("자기 헬스장 결제만 볼 수 있습니다.");
        }
        Map<String, Object> m = render(found, true).get(0);
        Map<String, Object> center = centerView.resource(centerId, false, false);
        Map<String, Object> o = jdbc.sql("select * from owners where id = :id").param("id", owner.id()).query().listOfRows().get(0);
        Long responded = ownerCenter.responded(owner, request.getHeader("X-Center-Id"));
        Map<String, Object> ownerRes = new LinkedHashMap<>();
        ownerRes.put("id", owner.id());
        ownerRes.put("name", o.get("name"));
        ownerRes.put("contact", o.get("contact"));
        ownerRes.put("email", o.get("email"));
        ownerRes.put("center_id", responded);
        ownerRes.put("created_at", Dates.isoUtc(Dates.plain(ts(o.get("created_at")))));
        ownerRes.put("deleted_at", Dates.isoUtc(Dates.plain(ts(o.get("deleted_at")))));
        center.put("owner", ownerRes);
        m.put("center", center);
        return ok(m);
    }

    // PaymentResource + 회원, 트레이너 (회원은 user 없이)
    List<Map<String, Object>> render(List<Map<String, Object>> rows, boolean unused) {
        Map<Long, Map<String, Object>> cu = members.byIds(rows.stream().map(r -> ((Number) r.get("center_user_id")).longValue()).distinct().toList());
        Map<Long, Map<String, Object>> tr = trainers.byIdsWithContact(rows.stream().filter(r -> r.get("trainer_id") != null).map(r -> ((Number) r.get("trainer_id")).longValue()).distinct().toList());
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> m = new LinkedHashMap<>(OwnerPaymentView.of(r));
            Map<String, Object> member = OwnerMemberView.withUser(cu.get(((Number) r.get("center_user_id")).longValue()));
            member.remove("user");
            m.put("center_user", member);
            m.put("trainer", r.get("trainer_id") == null ? null : tr.get(((Number) r.get("trainer_id")).longValue()));
            items.add(m);
        }
        return items;
    }

    private static Object ts(Object v) {
        return v instanceof java.sql.Timestamp t ? t.toLocalDateTime() : v;
    }

    private static Map<String, Object> ok(Object data) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", data);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }
}
