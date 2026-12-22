package kr.co.prot.api.owner;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.common.Dates;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** PHP PaymentResource (대표 경로, 결제의 예약 상태까지 읽은 모양). 관계(회원, 트레이너, 센터)는 싣지 않는다 */
@Component
public class OwnerPaymentView {

    private final JdbcClient jdbc;

    public OwnerPaymentView(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** PtTicket::payment (hasOne) — 이용권 id 별 결제 */
    public Map<Long, Map<String, Object>> byTicketIds(List<Long> ticketIds) {
        Map<Long, Map<String, Object>> out = new HashMap<>();
        if (ticketIds.isEmpty()) {
            return out;
        }
        for (Map<String, Object> r : jdbc.sql("select p.*, b.status as booking_status from payments p left join pt_bookings b on b.id = p.pt_booking_id where p.pt_ticket_id in (:ids) order by p.id desc")
                .param("ids", ticketIds).query().listOfRows()) {
            out.put(((Number) r.get("pt_ticket_id")).longValue(), of(r));
        }
        return out;
    }

    public static Map<String, Object> of(Map<String, Object> r) {
        int amount = ((Number) r.get("amount")).intValue();
        Integer refund = r.get("refund_amount") == null ? null : ((Number) r.get("refund_amount")).intValue();
        Integer refundTax = refund == null ? null : tax(amount) - tax(amount - refund);
        boolean refundable = !"REFUNDED".equals(r.get("status")) && !(r.get("pt_booking_id") != null && "PENDING".equals(r.get("booking_status")));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", ((Number) r.get("id")).longValue());
        m.put("center_user_id", num(r.get("center_user_id")));
        m.put("trainer_id", num(r.get("trainer_id")));
        m.put("membership_id", num(r.get("membership_id")));
        m.put("pt_ticket_id", num(r.get("pt_ticket_id")));
        m.put("product_name", r.get("product_name"));
        m.put("amount", amount);
        m.put("discount_amount", r.get("discount_amount") == null ? 0 : ((Number) r.get("discount_amount")).intValue());
        m.put("method", r.get("method"));
        m.put("installment_months", num(r.get("installment_months")));
        m.put("status", r.get("status"));
        m.put("paid_at", Dates.plain(ts(r.get("paid_at"))));
        m.put("refunded_at", Dates.plain(ts(r.get("refunded_at"))));
        m.put("refund_amount", refund);
        m.put("supply_amount", amount - tax(amount));
        m.put("tax_amount", tax(amount));
        m.put("refund_supply_amount", refund == null ? null : refund - refundTax);
        m.put("refund_tax_amount", refundTax);
        m.put("is_toss_payment", r.get("toss_payment_key") != null ? 1 : 0);
        m.put("is_refundable", refundable ? 1 : 0);
        return m;
    }

    private static int tax(int price) {
        return (int) Math.round(price / 11.0);
    }

    private static Object num(Object v) {
        return v == null ? null : ((Number) v).longValue();
    }

    private static Object ts(Object v) {
        return v instanceof java.sql.Timestamp t ? t.toLocalDateTime() : v;
    }
}
