package kr.co.prot.api.membership;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.common.Dates;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 회원이 보는 내 결제·환불 내역 (회원앱). 판매한 지점(결제의 지점)과 연락처, 해지·환불 진행 상태를 함께 준다.
 * 기록만 보여 주고 금액을 계산하거나 결제를 바꾸지 않는다. 대표가 남긴 메모는 주지 않는다
 */
@RestController
public class MemberPaymentController {

    private final JdbcClient jdbc;

    public MemberPaymentController(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @GetMapping("/api/my-payments")
    Map<String, Object> index() {
        long userId = CurrentAccount.get().orElseThrow().id();
        List<Map<String, Object>> rows = jdbc.sql("""
                        select p.id, p.product_name, p.amount, p.discount_amount, p.method, p.installment_months, p.status, p.paid_at, p.refunded_at, p.refund_amount,
                               p.membership_id, c.name as center_name, c.address as center_address, c.contact as center_contact
                        from payments p
                        join center_users cu on cu.id = p.center_user_id and cu.user_id = :u
                        join centers c on c.id = p.center_id
                        order by p.paid_at desc, p.id desc""")
                .param("u", userId).query().listOfRows();
        Map<Long, List<Map<String, Object>>> records = new LinkedHashMap<>();
        if (!rows.isEmpty()) {
            for (Map<String, Object> r : jdbc.sql("select payment_id, status, created_at from refund_records where payment_id in (:ids) order by id")
                    .param("ids", rows.stream().map(r -> r.get("id")).toList()).query().listOfRows()) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("status", r.get("status"));
                m.put("created_at", Dates.isoUtc(at(r.get("created_at"))));
                records.computeIfAbsent(((Number) r.get("payment_id")).longValue(), k -> new ArrayList<>()).add(m);
            }
        }
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            long id = ((Number) r.get("id")).longValue();
            Map<String, Object> center = new LinkedHashMap<>();
            center.put("name", r.get("center_name"));
            center.put("address", r.get("center_address"));
            center.put("contact", r.get("center_contact"));
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("type", r.get("membership_id") == null ? "PT" : "MEMBERSHIP");
            m.put("product_name", r.get("product_name"));
            m.put("amount", ((Number) r.get("amount")).longValue());
            m.put("discount_amount", ((Number) r.get("discount_amount")).longValue());
            m.put("method", r.get("method"));
            m.put("installment_months", ((Number) r.get("installment_months")).intValue());
            m.put("status", r.get("status"));
            m.put("paid_at", at(r.get("paid_at")));
            m.put("refunded_at", at(r.get("refunded_at")));
            m.put("refund_amount", r.get("refund_amount") == null ? null : ((Number) r.get("refund_amount")).longValue());
            m.put("center", center);
            m.put("refund_records", records.getOrDefault(id, List.of()));
            items.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", true);
        out.put("data", items);
        out.put("message", "성공적으로 처리되었습니다.");
        return out;
    }

    private static String at(Object value) {
        return Dates.plain(value instanceof java.sql.Timestamp t ? t.toLocalDateTime() : value);
    }
}
