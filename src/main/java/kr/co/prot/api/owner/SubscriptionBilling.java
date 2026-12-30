package kr.co.prot.api.owner;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import kr.co.prot.api.auth.SmsSender;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.NotInSpringException;
import kr.co.prot.api.notification.Notifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * PHP Services\SubscriptionBilling 중 토스페이먼츠를 부르지 않는 부분 (해지, 해지 취소, 관리자 금액 변경, 결제 없이 이용, 센터 삭제의 구독 정리).
 * 토스가 얽힌 갈래(빌링키 삭제, 결제를 낸 PT 신청의 환불)는 DB 에 쓰기 전에 NotInSpringException 으로 PHP 에 넘긴다.
 * 모든 메서드는 부르는 쪽의 트랜잭션 안에서 돈다. 문자, 알림, 뒤처리는 커밋 뒤에 한다 (PHP runAfterCommit)
 */
@Component
public class SubscriptionBilling {

    public static final String CONFIRMING_MESSAGE = "결제 결과를 확인하고 있습니다. 잠시 뒤 다시 시도해주세요.";
    public static final String NOTHING_TO_CANCEL_MESSAGE = "해지할 정기결제가 없습니다.";
    public static final String ALREADY_CANCELED_MESSAGE = "이미 해지를 신청한 헬스장입니다.";
    public static final String CANCEL_NOT_UNDOABLE_MESSAGE = "이용 기간이 남은 해지 예정 헬스장만 해지를 취소할 수 있습니다.";
    public static final String PRICE_NOT_EMPTIABLE_MESSAGE = "이용요금을 결제하고 있는 센터의 월 이용요금은 비울 수 없습니다.";
    public static final String KEY_REQUIRED_MESSAGE = "이 서버에는 이용요금을 결제할 토스페이먼츠 키가 없어 변경할 수 없습니다.";
    public static final String CENTER_NOT_DELETABLE_MESSAGE = "이용요금을 결제하고 있는 센터는 삭제할 수 없습니다. 해지를 접수하고 이용이 끝난 뒤 삭제해주세요.";
    public static final String CONTRACT_TERMS_MESSAGE = "계약 조건을 등록한 센터는 월 이용요금과 결제 없이 이용을 바꿀 수 없습니다. 계약 조건을 먼저 취소해주세요.";
    private static final int PRICE_NOTICE_DAYS = 30;

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final TransactionTemplate afterTx;
    private final Notifier notifier;
    private final SmsSender sms;
    private final boolean prod;
    private final boolean billingEnabled;

    public SubscriptionBilling(JdbcClient jdbc, TransactionTemplate tx, Notifier notifier, SmsSender sms, @Value("${prot.environment}") String environment,
                               @Value("${TOSS_BILLING_SECRET_KEY:}") String billingKey) {
        this.jdbc = jdbc;
        this.tx = tx;
        // 커밋 뒤 작업은 끝난 트랜잭션에 끼지 않게 새 트랜잭션으로 돈다
        this.afterTx = new TransactionTemplate(tx.getTransactionManager());
        this.afterTx.setPropagationBehavior(TransactionTemplate.PROPAGATION_REQUIRES_NEW);
        this.notifier = notifier;
        this.sms = sms;
        this.prod = "prod".equals(environment);
        this.billingEnabled = billingKey != null && !billingKey.isBlank();
    }

    // ---- 값으로 정해지는 것 (CenterSubscription) ----

    private static LocalDate today() {
        return LocalDate.now(Dates.SEOUL);
    }

    private static LocalDateTime now() {
        return LocalDateTime.now(Dates.SEOUL).withNano(0);
    }

    private static long num(Object v) {
        return v instanceof Boolean b ? (b ? 1 : 0) : ((Number) v).longValue();
    }

    private static Long numOrNull(Object v) {
        return v == null ? null : num(v);
    }

    private static LocalDate date(Object v) {
        return v == null ? null : v instanceof java.sql.Date d ? d.toLocalDate() : LocalDate.parse(v.toString());
    }

    public static boolean isExempt(Map<String, Object> s) {
        return num(s.get("is_exempt")) == 1;
    }

    private static boolean isRenewing(Map<String, Object> s) {
        return "ACTIVE".equals(s.get("status")) || "PAST_DUE".equals(s.get("status"));
    }

    public static boolean isPaying(Map<String, Object> s) {
        return !isExempt(s) && ("ACTIVE".equals(s.get("status")) || "PAST_DUE".equals(s.get("status")) || "CANCEL_RESERVED".equals(s.get("status")));
    }

    // PHP 는 period_ended_on 이 null 이면 빈 글자와 비교해 지난 것으로 본다
    public static boolean isPeriodEnded(Map<String, Object> s) {
        LocalDate ended = date(s.get("period_ended_on"));
        return ended == null || ended.isBefore(today());
    }

    private static boolean isUsable(Map<String, Object> s) {
        return isExempt(s) || isRenewing(s) || ("CANCEL_RESERVED".equals(s.get("status")) && !isPeriodEnded(s));
    }

    public boolean hasConfirmingPayment(long subscriptionId) {
        return jdbc.sql("select count(*) from subscription_payments where center_subscription_id = :id and status = 'CONFIRMING'").param("id", subscriptionId).query(Long.class).single() > 0;
    }

    public boolean isDeletable(Map<String, Object> s) {
        return !isPaying(s) && !hasConfirmingPayment(num(s.get("id")));
    }

    public Map<String, Object> lock(long subscriptionId) {
        return jdbc.sql("select * from center_subscriptions where id = :id for update").param("id", subscriptionId).query().singleRow();
    }

    private Long enteredPrice(Map<String, Object> s) {
        return s.get("scheduled_monthly_price") != null ? numOrNull(s.get("scheduled_monthly_price")) : numOrNull(s.get("monthly_price"));
    }

    // ---- 해지, 해지 취소 ----

    /**
     * 구독 행을 잠근 뒤 지점이 아직 이 대표의 것인지 다시 본다. 화면이 지점을 확인한 뒤 잠금을 기다리는 사이 지점 대표 이관이 끝났으면 새 대표의 구독을 건드리지 않는다.
     * 이관은 구독 행을 먼저 잠그므로 여기서 잠근 뒤에는 이관이 끝났거나 아직 시작하지 않은 것이다. 이 트랜잭션은 잠금 전에 읽은 것이 있어 그 읽기로 보지 않고 잠그며 읽는다
     */
    private boolean isOwnedBy(Map<String, Object> s, Long ownerId) {
        return ownerId == null || jdbc.sql("select count(*) from centers where id = :c and owner_id = :o and deleted_at is null lock in share mode")
                .param("c", num(s.get("center_id"))).param("o", ownerId).query(Long.class).single() > 0;
    }

    public String cancel(long subscriptionId, boolean isByAdmin) {
        return cancel(subscriptionId, isByAdmin, null);
    }

    /** 해지 신청. 신청할 수 없으면 거절 문구, 됐으면 null. ownerId 는 대표가 누른 해지일 때 그 대표 (관리자는 null) */
    public String cancel(long subscriptionId, boolean isByAdmin, Long ownerId) {
        Map<String, Object> s = lock(subscriptionId);
        String rejected;
        if (!isOwnedBy(s, ownerId)) {
            rejected = OwnerCenter.NOT_SELECTED;
        } else if (hasConfirmingPayment(subscriptionId)) {
            rejected = CONFIRMING_MESSAGE;
        } else if ("CANCEL_RESERVED".equals(s.get("status"))) {
            rejected = ALREADY_CANCELED_MESSAGE;
        } else if (isExempt(s)) {
            rejected = isByAdmin ? null : NOTHING_TO_CANCEL_MESSAGE;
        } else if (!isRenewing(s)) {
            rejected = NOTHING_TO_CANCEL_MESSAGE;
        } else {
            rejected = null;
        }
        if (rejected != null) {
            return rejected;
        }
        long centerId = num(s.get("center_id"));
        LocalDateTime now = now();
        if (isExempt(s) || isPeriodEnded(s)) {
            // 이용이 바로 끝난다: 카드(빌링키) 삭제와 예약 신청 환불은 토스라 PHP 가 한다
            requireNoBillingKey(s);
            requireNoPaidPendingBookings(centerId);
            jdbc.sql("update center_subscriptions set cancel_requested_at = :now, updated_at = :now where id = :id").param("now", now).param("id", subscriptionId).update();
            notifyCenter(centerId, "이용 종료 안내", "PROT 이용이 종료되었어요. 헬스장과 관련된 정보는 삭제될 예정이에요.");
            end(s, "CANCELED");
            return null;
        }
        jdbc.sql("update center_subscriptions set cancel_requested_at = :now, status = 'CANCEL_RESERVED', next_charge_on = null, updated_at = :now where id = :id").param("now", now).param("id", subscriptionId).update();
        LocalDate endedOn = date(s.get("period_ended_on"));
        notifyCenter(centerId, "이용 종료 안내", endedOn.getYear() + "년 " + endedOn.getMonthValue() + "월 " + endedOn.getDayOfMonth() + "일까지 이용하실 수 있어요. 이용이 끝나면 헬스장과 관련된 정보는 삭제될 예정이에요.");
        return null;
    }

    public String undoCancel(long subscriptionId) {
        return undoCancel(subscriptionId, null);
    }

    /** 해지 취소. 이용 기간이 남았을 때만 된다. ownerId 는 대표가 누른 취소일 때 그 대표 */
    public String undoCancel(long subscriptionId, Long ownerId) {
        Map<String, Object> s = lock(subscriptionId);
        if (!isOwnedBy(s, ownerId)) {
            return OwnerCenter.NOT_SELECTED;
        }
        if (!"CANCEL_RESERVED".equals(s.get("status")) || isPeriodEnded(s)) {
            return CANCEL_NOT_UNDOABLE_MESSAGE;
        }
        restore(s);
        return null;
    }

    private void restore(Map<String, Object> s) {
        LocalDate nextBillingOn = date(s.get("period_ended_on")).plusDays(1);
        jdbc.sql("update center_subscriptions set status = 'ACTIVE', cancel_requested_at = null, next_charge_on = :next, updated_at = :now where id = :id")
                .param("next", nextBillingOn).param("now", now()).param("id", num(s.get("id"))).update();
        notifyRestored(num(s.get("center_id")));
    }

    private void notifyRestored(long centerId) {
        notifyCenter(centerId, "계속 이용 안내", "이용 종료가 취소되어 계속 이용하실 수 있어요.");
    }

    // 이용을 끝낸다. 카드가 없는 구독만 온다 (requireNoBillingKey)
    private void end(Map<String, Object> s, String endReason) {
        long id = num(s.get("id"));
        boolean scheduled = s.get("scheduled_price_on") != null;
        jdbc.sql("update center_subscriptions set status = 'ENDED', is_exempt = 0, next_charge_on = null, retry_count = 0, ended_at = :now, end_reason = :reason"
                + (scheduled ? ", monthly_price = scheduled_monthly_price, scheduled_monthly_price = null, scheduled_price_on = null" : "") + ", updated_at = :now where id = :id")
                .param("now", now()).param("reason", endReason).param("id", id).update();
        long centerId = num(s.get("center_id"));
        // 이용이 끝난 센터에 조건이 남으면 대표가 다시 결제해 이용할 수 없다
        jdbc.sql("update center_contracts set canceled_at = :now, updated_at = :now where center_id = :c and canceled_at is null")
                .param("now", now()).param("c", centerId).update();
        afterCommit(() -> closeEndedCenter(centerId));
    }

    private void requireNoBillingKey(Map<String, Object> s) {
        if (s.get("billing_key") != null) {
            throw new NotInSpringException("토스 빌링키 삭제가 아직 Spring 에 없습니다: subscription=" + s.get("id"));
        }
    }

    private void requireNoPaidPendingBookings(long centerId) {
        long paid = jdbc.sql("select count(*) from payments p join pt_bookings b on b.id = p.pt_booking_id where b.center_id = :c and b.status = 'PENDING' and p.status = 'PAID'")
                .param("c", centerId).query(Long.class).single();
        if (paid > 0) {
            throw new NotInSpringException("결제를 낸 PT 예약 신청의 토스 환불이 아직 Spring 에 없습니다: center=" + centerId);
        }
    }

    // ---- 관리자 금액, 결제 없이 이용 ----

    private boolean hasContract(long centerId) {
        return jdbc.sql("select count(*) from center_contracts where center_id = :c and canceled_at is null").param("c", centerId).query(Long.class).single() > 0;
    }

    /** 월 금액(monthly_price)과 결제 없이 이용(is_exempt)을 바꾼다. $terms 에 없는 값은 잠근 행의 값 그대로다. 바꿀 수 없으면 거절 문구 */
    public String updateTerms(long subscriptionId, Map<String, Object> terms) {
        Map<String, Object> s = lock(subscriptionId);
        Long monthlyPrice = terms.containsKey("monthly_price") ? numOrNull(terms.get("monthly_price")) : enteredPrice(s);
        boolean isExempt = (terms.containsKey("is_exempt") && terms.get("is_exempt") != null ? num(terms.get("is_exempt")) : num(s.get("is_exempt"))) == 1;
        boolean priceChanged = !Objects.equals(monthlyPrice, enteredPrice(s));
        boolean exemptChanged = isExempt != isExempt(s);
        if (priceChanged || exemptChanged) {
            // 계약 조건(PHP 가 등록한다)이 있는 센터는 청구하지 않는다
            if (hasContract(num(s.get("center_id")))) {
                return CONTRACT_TERMS_MESSAGE;
            }
            if (hasConfirmingPayment(subscriptionId)) {
                return CONFIRMING_MESSAGE;
            }
            if (!billingEnabled && ((priceChanged && monthlyPrice != null) || (exemptChanged && !isExempt))) {
                return KEY_REQUIRED_MESSAGE;
            }
            if (monthlyPrice == null && !isExempt && isPaying(s)) {
                return PRICE_NOT_EMPTIABLE_MESSAGE;
            }
        } else {
            return null;
        }
        if (exemptChanged) {
            if (isExempt) {
                startExemption(s);
            } else {
                stopExemption(s);
            }
            s = jdbc.sql("select * from center_subscriptions where id = :id").param("id", subscriptionId).query().singleRow();
        }
        if (!Objects.equals(monthlyPrice, enteredPrice(s))) {
            changePrice(s, monthlyPrice);
        }
        return null;
    }

    // 결제 없이 이용을 끈다. 이용이 멈추면 이 센터가 지금 센터인 트레이너를 다른 센터로 옮긴다
    private void stopExemption(Map<String, Object> s) {
        long id = num(s.get("id"));
        jdbc.sql("update center_subscriptions set is_exempt = 0, updated_at = :now where id = :id").param("now", now()).param("id", id).update();
        Map<String, Object> after = jdbc.sql("select * from center_subscriptions where id = :id").param("id", id).query().singleRow();
        if (!isUsable(after)) {
            long centerId = num(s.get("center_id"));
            afterCommit(() -> reassignCurrentCentersOf(centerId));
        }
    }

    // 결제 없이 이용하게 한다. 결제하던 구독을 끝내고 카드를 지워 첫 결제 전으로 되돌린다
    private void startExemption(Map<String, Object> s) {
        long id = num(s.get("id"));
        long centerId = num(s.get("center_id"));
        boolean isCancelReserved = "CANCEL_RESERVED".equals(s.get("status"));
        requireNoBillingKey(s);
        if (!isUsable(s)) {
            jdbc.sql("update notices set pushed_at = :now, updated_at = :now where center_id = :c and deleted_at is null and is_push = 1 and pushed_at is null and published_at <= :now and (ended_on is null or ended_on >= :today)")
                    .param("now", now()).param("c", centerId).param("today", today()).update();
            afterCommit(() -> reassignCurrentCentersOf(centerId));
        }
        boolean scheduled = s.get("scheduled_price_on") != null;
        jdbc.sql("update center_subscriptions set is_exempt = 1, status = 'PENDING', billing_day = null, period_started_on = null, period_ended_on = null, next_charge_on = null, retry_count = 0, cancel_requested_at = null, ended_at = null, end_reason = null"
                + (scheduled ? ", monthly_price = scheduled_monthly_price, scheduled_monthly_price = null, scheduled_price_on = null" : "") + ", updated_at = :now where id = :id")
                .param("now", now()).param("id", id).update();
        if (isCancelReserved) {
            notifyRestored(centerId);
        }
    }

    // 월 금액을 바꾸고 대표에게 문자로 알린다 (이용약관 제8조 5항)
    private void changePrice(Map<String, Object> s, Long monthlyPrice) {
        long id = num(s.get("id"));
        long centerId = num(s.get("center_id"));
        String centerName = jdbc.sql("select name from centers where id = :id").param("id", centerId).query(String.class).single();
        String priceText = "월 " + String.format("%,d", monthlyPrice == null ? 0 : monthlyPrice) + "원(부가세 별도)";
        if (!isPaying(s)) {
            boolean isFirstPrice = s.get("monthly_price") == null;
            jdbc.sql("update center_subscriptions set updated_at = if(monthly_price <=> :p, updated_at, :now), monthly_price = :p where id = :id").param("p", monthlyPrice).param("now", now()).param("id", id).update();
            if (monthlyPrice != null) {
                sendSms(centerId, isFirstPrice
                        ? "[PROT] " + centerName + "의 이용요금이 " + priceText + "으로 등록되었습니다. 대표 웹 설정의 요금 결제에서 카드를 등록해주세요."
                        : "[PROT] " + centerName + "의 이용요금이 " + priceText + "으로 변경되었습니다.");
            }
            return;
        }
        if (Objects.equals(monthlyPrice, numOrNull(s.get("monthly_price")))) {
            jdbc.sql("update center_subscriptions set scheduled_monthly_price = null, scheduled_price_on = null, updated_at = :now where id = :id").param("now", now()).param("id", id).update();
            sendSms(centerId, "[PROT] " + centerName + "의 이용요금 변경이 취소되어 지금과 같이 " + priceText + "으로 결제됩니다.");
            return;
        }
        LocalDate changeOn = priceChangeOn(s);
        jdbc.sql("update center_subscriptions set scheduled_monthly_price = :p, scheduled_price_on = :on, updated_at = :now where id = :id").param("p", monthlyPrice).param("on", changeOn).param("now", now()).param("id", id).update();
        sendSms(centerId, "[PROT] " + centerName + "의 이용요금이 " + changeOn.getYear() + "년 " + changeOn.getMonthValue() + "월 " + changeOn.getDayOfMonth() + "일 결제부터 " + priceText + "으로 변경됩니다.");
    }

    // 지금 금액을 바꾸면 처음 적용할 결제일. 30일 뒤부터 처음 오는 결제일이다
    private LocalDate priceChangeOn(Map<String, Object> s) {
        LocalDate noticedOn = today().plusDays(PRICE_NOTICE_DAYS);
        LocalDate billingOn = date(s.get("period_ended_on")).plusDays(1);
        int billingDay = (int) num(s.get("billing_day"));
        while (billingOn.isBefore(noticedOn)) {
            LocalDate nextMonth = billingOn.withDayOfMonth(1).plusMonths(1);
            billingOn = nextMonth.withDayOfMonth(Math.min(billingDay, nextMonth.lengthOfMonth()));
        }
        return billingOn;
    }

    /** 센터 삭제 때 카드와 월 금액을 지운다 (구독 행을 잠근 트랜잭션 안에서) */
    public void stopBilling(Map<String, Object> s) {
        requireNoBillingKey(s);
        jdbc.sql("update center_subscriptions set updated_at = if(monthly_price is null, updated_at, :now), monthly_price = null where id = :id").param("now", now()).param("id", num(s.get("id"))).update();
    }

    // ---- 알림, 문자, 뒤처리 ----

    // 이 센터 회원(명부와 이어진 살아 있는 회원)과 퇴사하지 않은 트레이너에게 앱 알림을 보낸다. 회원, 트레이너를 나눠 넣는다
    private void notifyCenter(long centerId, String title, String message) {
        String centerName = jdbc.sql("select name from centers where id = :id").param("id", centerId).query(String.class).single();
        List<Long> users = jdbc.sql("select u.id from users u where u.deleted_at is null and exists (select 1 from center_users cu where cu.user_id = u.id and cu.center_id = :c and cu.deleted_at is null) order by u.id")
                .param("c", centerId).query(Long.class).list();
        List<Long> trainers = jdbc.sql("select t.id from trainers t where t.deleted_at is null and exists (select 1 from center_trainers ct where ct.trainer_id = t.id and ct.center_id = :c and ct.status != 'RESIGNED') order by t.id")
                .param("c", centerId).query(Long.class).list();
        notifier.send("user", users, "CENTER_USAGE", centerName + " " + title, message, "center", centerId);
        notifier.send("trainer", trainers, "CENTER_USAGE", centerName + " " + title, message, "center", centerId);
    }

    // 대표에게 문자를 보낸다. 탈퇴한 대표에게는 보내지 않고 운영이 아니면 PHP 도 보내지 않는다
    private void sendSms(long centerId, String message) {
        Map<String, Object> owner = jdbc.sql("select o.contact, o.deleted_at from centers c join owners o on o.id = c.owner_id where c.id = :id").param("id", centerId).query().singleRow();
        if (owner.get("deleted_at") != null) {
            return;
        }
        String contact = (String) owner.get("contact");
        afterCommit(() -> {
            if (prod) {
                sms.send(List.of(contact), message);
            }
        });
    }

    // 커밋 뒤에 할 일. 하나가 실패해도 이미 저장한 것과 나머지 일은 그대로 되게 오류만 남긴다
    private void afterCommit(Runnable task) {
        Runnable safe = () -> {
            try {
                task.run();
            } catch (RuntimeException e) {
                org.slf4j.LoggerFactory.getLogger(SubscriptionBilling.class).error("커밋 뒤 작업 실패", kr.co.prot.api.common.SafeLog.scrub(e));
            }
        };
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    safe.run();
                }
            });
        } else {
            safe.run();
        }
    }

    // CloseEndedCenter: 이 센터가 지금 센터인 트레이너를 옮기고 응답하지 않은 PT 예약 신청을 반려한다
    private void closeEndedCenter(long centerId) {
        reassignCurrentCentersOf(centerId);
        List<Long> bookings = jdbc.sql("select id from pt_bookings where center_id = :c and status = 'PENDING' order by id").param("c", centerId).query(Long.class).list();
        for (Long bookingId : bookings) {
            if (isCenterUsable(centerId)) {
                return;
            }
            try {
                afterTx.executeWithoutResult(st -> rejectBooking(bookingId));
            } catch (RuntimeException e) {
                org.slf4j.LoggerFactory.getLogger(SubscriptionBilling.class).error("PT 예약 반려 실패", kr.co.prot.api.common.SafeLog.scrub(e));
            }
        }
    }

    private boolean isCenterUsable(long centerId) {
        Map<String, Object> s = jdbc.sql("select * from center_subscriptions where center_id = :c").param("c", centerId).query().singleRow();
        return isUsable(s);
    }

    // PtBooking::reject (트레이너 반려와 같다). 결제를 낸 신청은 닫기 전에 걸러서 환불은 없다
    private void rejectBooking(long bookingId) {
        Map<String, Object> b = jdbc.sql("select * from pt_bookings where id = :id for update").param("id", bookingId).query().singleRow();
        if (!"PENDING".equals(b.get("status"))) {
            return;
        }
        LocalDateTime now = now();
        jdbc.sql("update pt_bookings set status = 'REJECTED', responded_at = :now, expired_at = null, updated_at = :now where id = :id").param("now", now).param("id", bookingId).update();
        Object userId = jdbc.sql("select user_id from center_users where id = :id").param("id", num(b.get("center_user_id"))).query().listOfRows().get(0).get("user_id");
        String trainerName = jdbc.sql("select name from trainers where id = :id").param("id", num(b.get("trainer_id"))).query(String.class).single();
        if (userId != null) {
            notifier.send("user", List.of(num(userId)), "PT_BOOKING_REJECTED", trainerName + " 트레이너", "PT 예약이 반려됐어요", "pt_booking", bookingId);
        }
    }

    /** CenterTrainer::reassignCurrentCentersOf */
    public void reassignCurrentCentersOf(long centerId) {
        List<Long> trainerIds = jdbc.sql("select trainer_id from center_trainers where center_id = :c and status != 'RESIGNED' order by id").param("c", centerId).query(Long.class).list();
        for (Long trainerId : trainerIds) {
            afterTx.executeWithoutResult(st -> reassignCurrentCenter(trainerId));
        }
    }

    // CenterTrainer::reassignCurrentCenter
    private void reassignCurrentCenter(long trainerId) {
        List<Map<String, Object>> rows = jdbc.sql("select id, center_id from trainers where id = :id and deleted_at is null for update").param("id", trainerId).query().listOfRows();
        if (rows.isEmpty()) {
            return;
        }
        Long current = numOrNull(rows.get(0).get("center_id"));
        Long currentWorking = current == null ? null : jdbc.sql("select ct.center_id from center_trainers ct join centers c on c.id = ct.center_id and c.deleted_at is null where ct.center_id = :c and ct.trainer_id = :t and ct.status != 'RESIGNED' limit 1")
                .param("c", current).param("t", trainerId).query(Long.class).optional().orElse(null);
        if (currentWorking != null && isCenterUsable(currentWorking)) {
            return;
        }
        List<Long> active = jdbc.sql("select ct.center_id from center_trainers ct join centers c on c.id = ct.center_id and c.deleted_at is null where ct.trainer_id = :t and ct.status = 'ACTIVE' order by ct.created_at desc, ct.id desc")
                .param("t", trainerId).query(Long.class).list();
        List<Long> usable = new ArrayList<>();
        for (Long c : active) {
            if (isCenterUsable(c)) {
                usable.add(c);
            }
        }
        Long next = !usable.isEmpty() ? usable.get(0) : currentWorking != null ? currentWorking : active.isEmpty() ? null : active.get(0);
        if (!Objects.equals(next, current)) {
            jdbc.sql("update trainers set center_id = :c, updated_at = :now where id = :id").param("c", next).param("now", now()).param("id", trainerId).update();
        }
    }
}
