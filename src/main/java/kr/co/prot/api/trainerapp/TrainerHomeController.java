package kr.co.prot.api.trainerapp;

import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.auth.Account;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.owner.Settlement;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\Trainer\HomeController::index — 홈의 읽지 않은 대화 수와 다음 수업 카드 */
@RestController
public class TrainerHomeController {

    private final JdbcClient jdbc;
    private final TrainerCenter trainerCenter;
    private final Settlement monthly;

    public TrainerHomeController(JdbcClient jdbc, TrainerCenter trainerCenter, Settlement monthly) {
        this.monthly = monthly;
        this.jdbc = jdbc;
        this.trainerCenter = trainerCenter;
    }

    @GetMapping("/api/trainer/home")
    Map<String, Object> index(HttpServletRequest request) {
        Account trainer = CurrentAccount.get().orElseThrow();
        Long centerId = trainerCenter.current(trainer, request.getHeader("X-Center-Id"));
        Map<String, Object> data = new LinkedHashMap<>();
        if (centerId == null) {
            data.put("unread_conversation_count", 0);
            data.put("next_lesson", null);
            return ok(data);
        }
        data.put("unread_conversation_count", jdbc.sql("""
                select count(*) from conversations c where c.center_id = :c and c.trainer_id = :t and c.type in ('USER_TRAINER', 'OWNER_TRAINER')
                and exists (select 1 from messages m where m.conversation_id = c.id and m.read_at is null and not (m.sender_type = 'trainer' and m.sender_id = :t))""")
                .param("c", centerId).param("t", trainer.id()).query(Long.class).single());
        data.put("next_lesson", nextLesson(trainer.id(), centerId));
        return ok(data);
    }

    // 진행 중 수업이 먼저, 없으면 오늘 예정 수업 가운데 예약 시간이 끝나지 않은 가장 빠른 수업
    private Map<String, Object> nextLesson(long trainerId, long centerId) {
        Map<String, Object> row = jdbc.sql("select * from lessons where trainer_id = :t and center_id = :c and status = 'IN_PROGRESS' limit 1")
                .param("t", trainerId).param("c", centerId).query().listOfRows().stream().findFirst().orElse(null);
        if (row == null) {
            LocalDate today = LocalDate.now(Dates.SEOUL);
            row = jdbc.sql("select * from lessons where trainer_id = :t and center_id = :c and status = 'SCHEDULED' and scheduled_ended_at > :now and scheduled_started_at >= :f and scheduled_started_at <= :to order by scheduled_started_at, id limit 1")
                    .param("t", trainerId).param("c", centerId).param("now", LocalDateTime.now(Dates.SEOUL)).param("f", today.atStartOfDay()).param("to", today.atTime(23, 59, 59))
                    .query().listOfRows().stream().findFirst().orElse(null);
        }
        if (row == null) {
            return null;
        }
        Map<String, Object> m = TrainerLessonView.of(row);
        Map<String, Object> cu = jdbc.sql("select id, name from center_users where id = :id").param("id", ((Number) row.get("center_user_id")).longValue()).query().listOfRows().get(0);
        Map<String, Object> member = new LinkedHashMap<>();
        member.put("id", ((Number) cu.get("id")).longValue());
        member.put("name", cu.get("name"));
        m.put("center_user", member);
        return m;
    }

    @GetMapping("/api/trainer/settlement")
    Map<String, Object> settlement(HttpServletRequest request) {
        Account trainer = CurrentAccount.get().orElseThrow();
        Long centerId = trainerCenter.current(trainer, request.getHeader("X-Center-Id"));
        Map<String, Object> d = new LinkedHashMap<>();
        if (centerId == null) {
            d.put("lesson_count", 0);
            d.put("payment_count", 0);
            d.put("settlement_amount", 0);
            return ok(d);
        }
        LocalDate first = LocalDate.now(Dates.SEOUL).withDayOfMonth(1);
        LocalDate last = first.plusMonths(1).minusDays(1);
        long lessons = jdbc.sql("select count(*) from lessons where trainer_id = :t and center_id = :c and status = 'COMPLETED' and scheduled_started_at between :f and :to")
                .param("t", trainer.id()).param("c", centerId).param("f", first.atStartOfDay()).param("to", last.atTime(23, 59, 59)).query(Long.class).single();
        // 예상 정산: 차감한 수업(진행, 기한 후 취소, 노쇼)만, 대표 웹 월 정산과 같은 계산. 지급률을 정하지 않았으면 100%
        long amount = Settlement.total(monthly.lines(centerId, YearMonth.from(first), trainer.id()).stream()
                .filter(line -> line.state() == Settlement.State.CONFIRMED || line.state() == Settlement.State.READY).toList());
        long payments = jdbc.sql("select count(*) from payments where trainer_id = :t and center_id = :c and paid_at between :f and :to")
                .param("t", trainer.id()).param("c", centerId).param("f", first.atStartOfDay()).param("to", last.atTime(23, 59, 59)).query(Long.class).single();
        d.put("lesson_count", lessons);
        d.put("payment_count", payments);
        d.put("settlement_amount", amount);
        return ok(d);
    }

    @GetMapping("/api/trainer/payments")
    Map<String, Object> payments(HttpServletRequest request) {
        Account trainer = CurrentAccount.get().orElseThrow();
        Long centerId = trainerCenter.current(trainer, request.getHeader("X-Center-Id"));
        List<Map<String, Object>> items = new java.util.ArrayList<>();
        if (centerId != null) {
            LocalDate first = LocalDate.now(Dates.SEOUL).withDayOfMonth(1);
            LocalDate last = first.plusMonths(1).minusDays(1);
            for (Map<String, Object> r : jdbc.sql("""
                    select p.*, cu.name as cu_name, b.status as booking_status, pt.lesson_minutes as ticket_minutes from payments p
                    left join center_users cu on cu.id = p.center_user_id left join pt_bookings b on b.id = p.pt_booking_id left join pt_tickets pt on pt.id = p.pt_ticket_id
                    where p.trainer_id = :t and p.center_id = :c and p.paid_at between :f and :to order by p.paid_at desc, p.id desc""")
                    .param("t", trainer.id()).param("c", centerId).param("f", first.atStartOfDay()).param("to", last.atTime(23, 59, 59)).query().listOfRows()) {
                long amount = ((Number) r.get("amount")).longValue();
                Long refund = r.get("refund_amount") == null ? null : ((Number) r.get("refund_amount")).longValue();
                Long refundTax = refund == null ? null : tax(amount) - tax(amount - refund);
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", ((Number) r.get("id")).longValue());
                m.put("center_user_id", r.get("center_user_id") == null ? null : ((Number) r.get("center_user_id")).longValue());
                m.put("trainer_id", trainer.id());
                m.put("membership_id", r.get("membership_id") == null ? null : ((Number) r.get("membership_id")).longValue());
                m.put("pt_ticket_id", r.get("pt_ticket_id") == null ? null : ((Number) r.get("pt_ticket_id")).longValue());
                m.put("product_name", r.get("product_name"));
                m.put("lesson_minutes", r.get("ticket_minutes") == null ? null : ((Number) r.get("ticket_minutes")).intValue());
                m.put("amount", amount);
                m.put("discount_amount", r.get("discount_amount") == null ? 0 : ((Number) r.get("discount_amount")).longValue());
                m.put("method", r.get("method"));
                m.put("installment_months", r.get("installment_months") == null ? null : ((Number) r.get("installment_months")).longValue());
                m.put("status", r.get("status"));
                m.put("paid_at", Dates.plain(r.get("paid_at")));
                m.put("refunded_at", Dates.plain(r.get("refunded_at")));
                m.put("refund_amount", refund);
                m.put("supply_amount", amount - tax(amount));
                m.put("tax_amount", tax(amount));
                m.put("refund_supply_amount", refundTax == null ? null : refund - refundTax);
                m.put("refund_tax_amount", refundTax);
                m.put("is_toss_payment", r.get("toss_payment_key") != null ? 1 : 0);
                boolean rejected = "REFUNDED".equals(r.get("status")) || (r.get("pt_booking_id") != null && "PENDING".equals(r.get("booking_status")));
                m.put("is_refundable", rejected ? 0 : 1);
                Map<String, Object> cu = new LinkedHashMap<>();
                cu.put("id", m.get("center_user_id"));
                cu.put("name", r.get("cu_name"));
                m.put("center_user", cu);
                items.add(m);
            }
        }
        return Map.of("data", items);
    }

    // MathUtils::getTaxAmount — 11 로 나눠 반올림
    private static long tax(long price) {
        return Math.round(price / 11.0);
    }

    private static Map<String, Object> ok(Object data) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", data);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }
}
