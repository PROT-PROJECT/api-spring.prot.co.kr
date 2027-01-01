package kr.co.prot.api.owner;

import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.ModelNotFoundException;
import kr.co.prot.api.common.Rules;
import kr.co.prot.api.membership.MembershipBundles;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * PHP Api\Owner\PaymentController 의 store, refund, receipt 와 SubscriptionController::show.
 * 토스페이먼츠를 부르는 일(토스 결제의 환불 취소, 영수증 조회, 해지 기간이 지난 구독 끝내기)은 Spring 에 없어 그 경우만 오류로 멈춘다
 */
@RestController
public class OwnerPaymentWriteController {

    private static final List<String> METHODS = List.of("CARD", "CASH", "TRANSFER", "EASY_PAY");
    private static final List<String> INSTALLMENTS = List.of("0", "2", "3", "4", "5", "6", "7", "8", "9", "10", "11", "12");
    private static final Map<String, String> ATTRS = Map.of("refund_amount", "환불 금액");

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final OwnerCenter ownerCenter;
    private final OwnerPaymentController payments;
    private final OwnerCenterView centerView;
    private final MembershipBundles bundles;
    private final kr.co.prot.api.notification.Notifier notifier;

    public OwnerPaymentWriteController(JdbcClient jdbc, TransactionTemplate tx, OwnerCenter ownerCenter, OwnerPaymentController payments, OwnerCenterView centerView, MembershipBundles bundles, kr.co.prot.api.notification.Notifier notifier) {
        this.notifier = notifier;
        this.jdbc = jdbc;
        this.tx = tx;
        this.ownerCenter = ownerCenter;
        this.payments = payments;
        this.centerView = centerView;
        this.bundles = bundles;
    }

    private static Map<String, Object> ok(Object data) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", data);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }

    private static long lng(Object v) {
        return ((Number) v).longValue();
    }

    private long centerId(HttpServletRequest request) {
        return ownerCenter.currentOrFail(CurrentAccount.get().orElseThrow(), request.getHeader("X-Center-Id"));
    }

    private Map<String, Object> findPayment(String idText) {
        List<Map<String, Object>> found = idText.matches("\\d{1,18}") ? jdbc.sql("select * from payments where id = :id").param("id", Long.parseLong(idText)).query().listOfRows() : List.of();
        if (found.isEmpty()) {
            throw new ModelNotFoundException("App\\Models\\Payment", idText);
        }
        return found.get(0);
    }

    private Map<String, Object> render(long id) {
        List<Map<String, Object>> rows = jdbc.sql("select p.*, b.status as booking_status from payments p left join pt_bookings b on b.id = p.pt_booking_id where p.id = :id").param("id", id).query().listOfRows();
        return payments.render(rows, false).get(0);
    }

    /** 결제를 남기지 않은 PT 이용권에 현장 결제 기록 남기기. 금액, 상품명, 트레이너는 이용권 값이다. 한 이용권에 결제는 하나다 */
    @PostMapping("/api/owner/payments")
    Map<String, Object> store(@RequestBody(required = false) Map<String, Object> in, HttpServletRequest request) {
        Rules r = Rules.ofBody(in, Map.of());
        r.required("pt_ticket_id").integerBetween("pt_ticket_id", Long.MIN_VALUE, Long.MAX_VALUE);
        r.required("method").in("method", METHODS);
        r.integerBetween("installment_months", Long.MIN_VALUE, Long.MAX_VALUE).inAlso("installment_months", INSTALLMENTS);
        r.validate();
        String method = r.get("method");
        int months = r.filled("installment_months") ? Integer.parseInt(r.get("installment_months").replaceFirst("^\\+", "")) : 0;
        if (months > 0 && !"CARD".equals(method)) {
            throw new FailedException("할부는 카드 결제만 고를 수 있습니다.");
        }
        String notMine = "자기 헬스장 이용권에만 결제를 남길 수 있습니다.";
        List<Map<String, Object>> found = jdbc.sql("select * from pt_tickets where id = :id and deleted_at is null").param("id", Long.parseLong(r.get("pt_ticket_id").replaceFirst("^\\+", ""))).query().listOfRows();
        if (found.isEmpty() || lng(found.get(0).get("center_id")) != centerId(request)) {
            throw new FailedException(notMine);
        }
        Map<String, Object> first = found.get(0);
        Object result = tx.execute(st -> {
            // 잠그는 순서는 트레이너, 명부 행, 이용권이다
            if (first.get("trainer_id") != null) {
                jdbc.sql("select id from trainers where id = :id lock in share mode").param("id", lng(first.get("trainer_id"))).query().listOfRows();
            }
            jdbc.sql("select id from center_users where id = :id lock in share mode").param("id", lng(first.get("center_user_id"))).query().listOfRows();
            List<Map<String, Object>> locked = jdbc.sql("select * from pt_tickets where id = :id and deleted_at is null for update").param("id", lng(first.get("id"))).query().listOfRows();
            if (locked.isEmpty()) {
                return notMine;
            }
            Map<String, Object> t = locked.get(0);
            if (lng(t.get("price")) == 0) {
                return "0원 이용권은 결제를 남기지 않습니다.";
            }
            if (jdbc.sql("select count(*) from payments where pt_ticket_id = :id").param("id", lng(t.get("id"))).query(Long.class).single() > 0) {
                return "이미 결제를 남긴 이용권입니다.";
            }
            LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
            GeneratedKeyHolder keys = new GeneratedKeyHolder();
            jdbc.sql("""
                    insert into payments (center_id, center_user_id, trainer_id, pt_ticket_id, product_name, amount, method, installment_months, status, paid_at, created_at, updated_at)
                    values (:center, :cu, :trainer, :ticket, :name, :amount, :method, :months, 'PAID', :now, :now, :now)""")
                    .param("center", lng(t.get("center_id"))).param("cu", lng(t.get("center_user_id"))).param("trainer", t.get("trainer_id"), java.sql.Types.BIGINT).param("ticket", lng(t.get("id")))
                    .param("name", t.get("name")).param("amount", lng(t.get("price"))).param("method", method).param("months", months).param("now", now).update(keys);
            return keys.getKey().longValue();
        });
        if (result instanceof String message) {
            throw new FailedException(message);
        }
        return ok(render((Long) result));
    }

    /** 환불. 금액은 대표가 넣고(1원 이상 결제 금액 이하) 한 결제는 한 번만 환불한다 */
    @PatchMapping("/api/owner/payments/{id}/refund")
    Map<String, Object> refund(@PathVariable("id") String idText, @RequestBody(required = false) Map<String, Object> in, HttpServletRequest request) {
        Map<String, Object> payment = findPayment(idText);
        Rules r = Rules.ofBody(in, ATTRS);
        r.required("refund_amount");
        String v = r.get("refund_amount");
        if (v != null && v.matches("^[+-]?\\d{19,}$")) {
            r.addErrorAlso("refund_amount", "환불 금액", ":attribute(은)는 정수여야 합니다.");
        } else {
            r.integerBetween("refund_amount", 1, Long.MAX_VALUE);
        }
        if (v != null && (!v.matches("\\d+") || v.length() > 10)) {
            r.addErrorAlso("refund_amount", "환불 금액", ":attribute(은)는 10자리 이하의 숫자여야 합니다.");
        }
        r.validate();
        if (lng(payment.get("center_id")) != centerId(request)) {
            throw new FailedException("자기 헬스장 결제만 환불할 수 있습니다.");
        }
        long amount = Long.parseLong(r.get("refund_amount").replaceFirst("^\\+", ""));
        long id = lng(payment.get("id"));
        String rejected = tx.execute(st -> {
            // 신청 때 결제한 결제는 수락, 반려, 회원 취소와 같은 신청 행을 먼저 잡아 줄을 세운다
            Map<String, Object> booking = payment.get("pt_booking_id") == null ? null
                    : jdbc.sql("select * from pt_bookings where id = :id for update").param("id", lng(payment.get("pt_booking_id"))).query().listOfRows().stream().findFirst().orElse(null);
            Map<String, Object> p = jdbc.sql("select * from payments where id = :id for update").param("id", id).query().listOfRows().get(0);
            if ("REFUNDED".equals(p.get("status"))) {
                return "이미 환불한 결제입니다.";
            }
            if (p.get("pt_booking_id") != null && booking != null && "PENDING".equals(booking.get("status"))) {
                return "아직 수락하지 않은 예약 신청의 결제입니다. 트레이너가 반려하거나 회원이 신청을 취소하면 전액 환불됩니다.";
            }
            if (amount > lng(p.get("amount"))) {
                return "환불 금액은 결제 금액보다 클 수 없습니다.";
            }
            // ponytail: 토스페이먼츠 결제 취소(TossPayments::cancel)가 Spring 에 없어 토스로 받은 결제는 PHP 가 처리한다
            if (p.get("toss_payment_key") != null) {
                throw new kr.co.prot.api.common.NotInSpringException("토스 결제의 환불 취소는 아직 Spring 에 없습니다: payment=" + id);
            }
            LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
            jdbc.sql("update payments set status = 'REFUNDED', refunded_at = :now, refund_amount = :a, updated_at = :now where id = :id").param("now", now).param("a", amount).param("id", id).update();
            if (p.get("pt_ticket_id") != null) {
                long ticket = lng(p.get("pt_ticket_id"));
                jdbc.sql("select id from pt_tickets where id = :id for update").param("id", ticket).query().listOfRows();
                jdbc.sql("update pt_tickets set refunded_at = :now, updated_at = :now where id = :id").param("now", now).param("id", ticket).update();
                List<Long> canceled = jdbc.sql("select id from lessons where pt_ticket_id = :t and status = 'SCHEDULED' for update").param("t", ticket).query(Long.class).list();
                jdbc.sql("update lessons set status = 'CANCELED', updated_at = :now where pt_ticket_id = :t and status = 'SCHEDULED'").param("now", now).param("t", ticket).update();
                canceled.forEach(lessonId -> notifier.sendLessonChange(lessonId, "LESSON_CANCELED", label -> "환불로 " + label + " PT 수업이 취소됐어요"));
            }
            if (p.get("membership_id") != null) {
                jdbc.sql("update memberships set refunded_at = :now, updated_at = :now where id = :id").param("now", now).param("id", lng(p.get("membership_id"))).update();
                // 통합 회원권이면 이용 지점의 회원권도 같이 환불된다
                bundles.copyRefund(lng(p.get("membership_id")), now, now);
            }
            if (p.get("user_coupon_id") != null && amount == lng(p.get("amount"))) {
                List<Map<String, Object>> coupon = jdbc.sql("select * from user_coupons where id = :id for update").param("id", lng(p.get("user_coupon_id"))).query().listOfRows();
                if (!coupon.isEmpty() && coupon.get(0).get("payment_id") != null && lng(coupon.get(0).get("payment_id")) == id) {
                    jdbc.sql("update user_coupons set used_at = null, payment_id = null, updated_at = :now where id = :id").param("now", now).param("id", lng(p.get("user_coupon_id"))).update();
                }
            }
            return null;
        });
        if (rejected != null) {
            throw new FailedException(rejected);
        }
        return ok(render(id));
    }

    /** 영수증 출력. 토스페이먼츠로 받은 결제만 된다 (대표가 기록한 현장 결제는 거절) */
    @GetMapping("/api/owner/payments/{id}/receipt")
    Map<String, Object> receipt(@PathVariable("id") String idText, HttpServletRequest request) {
        Map<String, Object> payment = findPayment(idText);
        if (lng(payment.get("center_id")) != centerId(request)) {
            throw new FailedException("자기 헬스장 결제만 볼 수 있습니다.");
        }
        if (payment.get("toss_payment_key") == null) {
            throw new FailedException("회원앱에서 결제한 결제만 영수증을 출력할 수 있습니다.");
        }
        // ponytail: 토스페이먼츠 결제 조회(TossPayments::find)가 Spring 에 없다
        throw new kr.co.prot.api.common.NotInSpringException("토스 영수증 조회는 아직 Spring 에 없습니다: payment=" + payment.get("id"));
    }

    /** 지금 센터의 구독. 해지 확인 모달이 보여줄 사람 수와 트레이너가 아직 응답하지 않은 PT 예약 신청 수를 같이 준다 */
    @GetMapping("/api/owner/subscription")
    Map<String, Object> subscription(HttpServletRequest request) {
        long centerId = centerId(request);
        Map<String, Object> s = centerView.subscription(centerId);
        if (s == null) {
            throw new IllegalStateException("센터에 구독이 없습니다: center=" + centerId);
        }
        // ponytail: 해지한 기간이 지났는데 종료 명령이 아직 돌지 않았으면 PHP 는 여기서 끝낸다(토스 빌링키 삭제 포함). Spring 에는 그 끝내기가 없다
        Map<String, Object> raw = jdbc.sql("select status, period_ended_on from center_subscriptions where center_id = :c").param("c", centerId).query().listOfRows().get(0);
        if ("CANCEL_RESERVED".equals(raw.get("status")) && raw.get("period_ended_on") != null && ((java.sql.Date) raw.get("period_ended_on")).toLocalDate().isBefore(LocalDate.now(Dates.SEOUL))) {
            throw new kr.co.prot.api.common.NotInSpringException("해지 기간이 지난 구독 끝내기는 아직 Spring 에 없습니다: center=" + centerId);
        }
        Map<String, Object> data = new LinkedHashMap<>(s);
        data.put("user_count", jdbc.sql("select count(*) from users u where u.deleted_at is null and exists (select 1 from center_users cu where cu.user_id = u.id and cu.center_id = :c and cu.deleted_at is null)").param("c", centerId).query(Long.class).single());
        data.put("trainer_count", jdbc.sql("select count(*) from trainers t where t.deleted_at is null and exists (select 1 from center_trainers ct where ct.trainer_id = t.id and ct.center_id = :c and ct.status != 'RESIGNED')").param("c", centerId).query(Long.class).single());
        data.put("pending_booking_count", jdbc.sql("select count(*) from pt_bookings where center_id = :c and status = 'PENDING'").param("c", centerId).query(Long.class).single());
        return ok(data);
    }
}
