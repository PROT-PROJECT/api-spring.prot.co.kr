package kr.co.prot.api.booking;

import kr.co.prot.api.contract.Contracts;
import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.auth.Account;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.common.Dates;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\PtBookingController::options — 예약 옵션 세 묶음 (무료 체험 상품, PT 결제 상품, 다회권 보유) */
@RestController
public class BookingOptionsController {

    private final Bookability bookability;
    private final Contracts contracts;
    private final JdbcClient jdbc;
    private final boolean prod;

    public BookingOptionsController(Bookability bookability, Contracts contracts, JdbcClient jdbc, @Value("${prot.environment:local}") String environment) {
        this.bookability = bookability;
        this.contracts = contracts;
        this.jdbc = jdbc;
        this.prod = "prod".equals(environment);
    }

    @GetMapping("/api/trainers/{trainer}/booking-options")
    Map<String, Object> options(@PathVariable("trainer") String trainer, HttpServletRequest request) {
        Account user = CurrentAccount.get().orElseThrow();
        Bookability.Target target = bookability.require(user, trainer, request.getHeader("X-Center-Id"));
        LocalDate today = LocalDate.now(Dates.SEOUL);

        List<Map<String, Object>> products = jdbc.sql("select * from pt_products where center_id = :c and trainer_id = :t and is_visible = 1 and deleted_at is null order by `order`, id")
                .param("c", target.centerId()).param("t", target.trainerId()).query().listOfRows();
        boolean receivesAppPayment = !prod || jdbc.sql("select count(*) from center_toss_keys where center_id = :c and deleted_at is null").param("c", target.centerId()).query(Long.class).single() > 0;

        // 무료 체험은 명부 행마다 한 번이다 (같은 센터, 같은 연락처의 명부 행 전체). 받았거나 신청 중이면 묶음을 비운다
        boolean usedTrial = hasUsedTrial(target.centerUserId());
        List<Map<String, Object>> trial = new ArrayList<>();
        List<Map<String, Object>> normal = new ArrayList<>();
        for (Map<String, Object> p : products) {
            if ("TRIAL".equals(p.get("type")) && !usedTrial) {
                trial.add(product(p, receivesAppPayment));
            } else if ("NORMAL".equals(p.get("type"))) {
                normal.add(product(p, receivesAppPayment));
            }
        }

        // 지금 PT 이용권 기준(기간 안, 남은 횟수 1 이상)에서 대기 신청 수를 뺀 남은 횟수가 1 이상인 것
        // 서명 전인 이용권은 예약에 쓸 수 없어 따로 내려 준다 (화면이 서명을 안내하고 같은 상품을 다시 권하지 않게)
        List<Map<String, Object>> tickets = new ArrayList<>();
        List<Map<String, Object>> unsigned = new ArrayList<>();
        for (Map<String, Object> t : jdbc.sql("""
                select t.*, (select count(*) from lessons l where l.pt_ticket_id = t.id and (l.status != 'CANCELED' or l.is_late_canceled = 1)) as used_count,
                       (select count(*) from pt_bookings b where b.pt_ticket_id = t.id and b.status = 'PENDING') as pending_count
                from pt_tickets t where t.center_user_id = :cu and t.trainer_id = :tr and t.deleted_at is null and t.refunded_at is null
                  and t.started_on <= :today and t.expired_on >= :today
                order by t.expired_on, t.id""")
                .param("cu", target.centerUserId()).param("tr", target.trainerId()).param("today", today).query().listOfRows()) {
            long used = ((Number) t.get("used_count")).longValue();
            int lessonCount = ((Number) t.get("lesson_count")).intValue();
            if (used >= lessonCount || lessonCount - used - ((Number) t.get("pending_count")).longValue() < 1) {
                continue;
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", ((Number) t.get("id")).longValue());
            m.put("center_user_id", target.centerUserId());
            m.put("trainer_id", ((Number) t.get("trainer_id")).longValue());
            m.put("name", t.get("name"));
            m.put("type", t.get("type"));
            m.put("lesson_count", lessonCount);
            m.put("lesson_minutes", ((Number) t.get("lesson_minutes")).intValue());
            m.put("price", ((Number) t.get("price")).longValue());
            m.put("started_on", t.get("started_on").toString());
            m.put("expired_on", t.get("expired_on").toString());
            m.put("refunded_at", null);
            m.put("used_count", used);
            m.put("remaining_count", lessonCount - used);
            Long contractId = contracts.unsignedTicketContract(((Number) t.get("id")).longValue());
            if (contractId == null) {
                tickets.add(m);
            } else {
                m.put("contract_id", contractId);
                unsigned.add(m);
            }
        }

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("trial_products", trial);
        data.put("products", normal);
        data.put("pt_tickets", tickets);
        if (!unsigned.isEmpty()) {
            data.put("unsigned_tickets", unsigned);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", data);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }

    private Map<String, Object> product(Map<String, Object> p, boolean receivesAppPayment) {
        long price = ((Number) p.get("price")).longValue();
        int lessonCount = ((Number) p.get("lesson_count")).intValue();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", ((Number) p.get("id")).longValue());
        m.put("trainer_id", ((Number) p.get("trainer_id")).longValue());
        m.put("type", p.get("type"));
        m.put("name", p.get("name"));
        m.put("subtitle", p.get("subtitle"));
        m.put("lesson_count", lessonCount);
        m.put("lesson_minutes", ((Number) p.get("lesson_minutes")).intValue());
        m.put("price", price);
        m.put("valid_months", ((Number) p.get("valid_months")).intValue());
        m.put("valid_days", p.get("valid_days") == null ? null : ((Number) p.get("valid_days")).intValue());
        m.put("is_visible", p.get("is_visible") instanceof Boolean b ? (b ? 1 : 0) : ((Number) p.get("is_visible")).intValue());
        m.put("pause_rule", kr.co.prot.api.common.PauseRule.parse(p.get("pause_rule")));
        m.put("order", ((Number) p.get("order")).longValue());
        m.put("price_per_lesson", price / lessonCount);
        // 값을 받는 상품(일반이고 가격이 있다)이고 센터가 앱 결제를 받을 때만 결제창을 띄운다 (PtProduct::requiresAppPayment)
        m.put("requires_payment", "NORMAL".equals(p.get("type")) && price > 0 && receivesAppPayment ? 1 : 0);
        return m;
    }

    // CenterUser::hasUsedTrial — 같은 센터, 같은 연락처의 명부 행(지운 것 포함)이 돌려주지 않은 체험 이용권을 받았거나 체험 신청이 대기 중이다
    private boolean hasUsedTrial(long centerUserId) {
        String sameContact = "select id from center_users where center_id = (select center_id from center_users where id = :cu) and contact = (select contact from center_users where id = :cu)";
        boolean trialTicket = jdbc.sql("""
                select count(*) from pt_tickets t where t.center_user_id in (%s) and t.type = 'TRIAL'
                  and not (t.deleted_at is not null
                    and exists (select 1 from pt_bookings b where b.pt_ticket_id = t.id and b.status = 'CANCELED' and b.pt_product_id is not null)
                    and not exists (select 1 from lessons l where l.pt_ticket_id = t.id and (l.status != 'CANCELED' or l.is_late_canceled = 1)))"""
                .formatted(sameContact)).param("cu", centerUserId).query(Long.class).single() > 0;
        return trialTicket || jdbc.sql("""
                select count(*) from pt_bookings b where b.center_user_id in (%s) and b.status = 'PENDING'
                  and exists (select 1 from pt_products p where p.id = b.pt_product_id and p.deleted_at is null and p.type = 'TRIAL')"""
                .formatted(sameContact)).param("cu", centerUserId).query(Long.class).single() > 0;
    }
}
