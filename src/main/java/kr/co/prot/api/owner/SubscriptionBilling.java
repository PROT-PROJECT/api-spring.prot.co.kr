package kr.co.prot.api.owner;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import kr.co.prot.api.auth.SmsSender;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.ModelNotFoundException;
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
    public static final String CONTRACT_PAYING_MESSAGE = "이용요금을 결제하고 있는 센터는 계약 조건을 등록할 수 없습니다. 해지를 접수하고 이용이 끝난 뒤 등록해주세요.";
    public static final String CONTRACT_ENDED_MESSAGE = "이용이 끝난 센터입니다. 결제 없이 이용으로 바꾼 뒤 계약 조건을 등록해주세요.";
    public static final String CONTRACT_CHANGED_MESSAGE = "계약 조건이 바뀌었습니다. 새로고침해 다시 확인해주세요.";
    // PHP CenterSubscription::NOT_MY_CENTER_MESSAGE (카드 등록과 같은 문구를 계약 동의에도 쓴다)
    public static final String NOT_MY_CENTER_MESSAGE = "내 헬스장의 카드만 등록할 수 있습니다.";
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

    private boolean isAlive(long centerId) {
        return jdbc.sql("select count(*) from centers where id = :c and deleted_at is null lock in share mode").param("c", centerId).query(Long.class).single() > 0;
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
        cancelCurrentContract(centerId);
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

    // ---- 지점별 계약 조건 (PHP CenterContract, SubscriptionBilling 의 registerContract, cancelContract, agreeContract) ----

    /** 관리자가 보낸 계약 조건. 금액은 공급가액(부가세 별도)이다 */
    public record ContractTerms(String usageStartedOn, long freeMonths, long discountMonths, Long discountSupplyAmount, long regularSupplyAmount) {
    }

    // 지금 조건은 canceled_at 이 없는 행이고 센터마다 하나다
    private Map<String, Object> currentContract(long centerId) {
        return jdbc.sql("select id, date_format(usage_started_on, '%Y-%m-%d') as usage_started_on, free_months, discount_months, discount_supply_amount, regular_supply_amount,"
                        + " date_format(agreed_at, '%Y-%m-%d %H:%i:%s') as agreed_at, agreed_owner_id from center_contracts where center_id = :c and canceled_at is null limit 1")
                .param("c", centerId).query().listOfRows().stream().findFirst().orElse(null);
    }

    private void cancelCurrentContract(long centerId) {
        jdbc.sql("update center_contracts set canceled_at = :now, updated_at = :now where center_id = :c and canceled_at is null")
                .param("now", now()).param("c", centerId).update();
    }

    private long ownerIdOf(long centerId) {
        return jdbc.sql("select owner_id from centers where id = :c").param("c", centerId).query(Long.class).single();
    }

    // 지금 센터 대표가 동의했는지. 대표가 바뀌면 다시 동의받는다
    private static boolean isAgreed(Map<String, Object> contract, long ownerId) {
        return contract.get("agreed_at") != null && contract.get("agreed_owner_id") != null && num(contract.get("agreed_owner_id")) == ownerId;
    }

    private static boolean hasTerms(Map<String, Object> c, ContractTerms terms) {
        return c.get("usage_started_on").equals(terms.usageStartedOn())
                && num(c.get("free_months")) == terms.freeMonths() && num(c.get("discount_months")) == terms.discountMonths()
                && Objects.requireNonNullElse(numOrNull(c.get("discount_supply_amount")), 0L) == Objects.requireNonNullElse(terms.discountSupplyAmount(), 0L).longValue()
                && num(c.get("regular_supply_amount")) == terms.regularSupplyAmount();
    }

    /**
     * 관리자가 지점의 계약 조건을 등록한다. 등록할 수 없으면 거절 문구. 저장된 조건과 같으면 아무것도 하지 않아 대표의 동의가 남는다.
     * 조건이 있는 센터는 청구하지 않으므로 결제 없이 이용으로 바꿔 계속 이용하게 한다
     */
    public String registerContract(long subscriptionId, ContractTerms terms, long adminId) {
        Map<String, Object> s = lock(subscriptionId);
        // 지점을 확인한 뒤 잠금을 기다리는 사이 삭제됐으면, 삭제가 비운 요금을 다시 채우지 않고 없는 지점으로 답한다 (PHP 에는 이 확인이 없다)
        if (!isAlive(num(s.get("center_id")))) {
            throw new ModelNotFoundException("App\\Models\\Center", String.valueOf(s.get("center_id")));
        }
        if (hasConfirmingPayment(subscriptionId)) {
            return CONFIRMING_MESSAGE;
        }
        if (isPaying(s)) {
            return CONTRACT_PAYING_MESSAGE;
        }
        if ("ENDED".equals(s.get("status"))) {
            return CONTRACT_ENDED_MESSAGE;
        }
        long centerId = num(s.get("center_id"));
        Map<String, Object> current = currentContract(centerId);
        if (current != null && hasTerms(current, terms)) {
            return null;
        }
        cancelCurrentContract(centerId);
        if (!isExempt(s)) {
            startExemption(s);
        }
        LocalDateTime now = now();
        jdbc.sql("insert into center_contracts (center_id, usage_started_on, free_months, discount_months, discount_supply_amount, regular_supply_amount, admin_id, created_at, updated_at)"
                        + " values (:c, :on, :free, :months, :discount, :regular, :admin, :now, :now)")
                .param("c", centerId).param("on", terms.usageStartedOn()).param("free", terms.freeMonths()).param("months", terms.discountMonths())
                .param("discount", terms.discountSupplyAmount(), java.sql.Types.BIGINT).param("regular", terms.regularSupplyAmount()).param("admin", adminId).param("now", now).update();
        // 월 이용요금이 비어 있으면 대표 웹이 요금 결제 화면을 감춰 동의할 수 없다
        jdbc.sql("update center_subscriptions set updated_at = if(monthly_price <=> :p, updated_at, :now), monthly_price = :p where id = :id")
                .param("p", terms.regularSupplyAmount()).param("now", now).param("id", subscriptionId).update();
        String centerName = jdbc.sql("select name from centers where id = :id").param("id", centerId).query(String.class).single();
        sendSms(centerId, "[PROT] " + centerName + "의 이용요금 계약 조건이 등록되었습니다. 대표 웹 설정의 요금 결제에서 금액과 일정을 확인하고 동의해주세요.");
        return null;
    }

    /** 관리자가 계약 조건을 취소한다. 결제 없이 이용은 그대로 둔다 */
    public void cancelContract(long subscriptionId) {
        cancelCurrentContract(num(lock(subscriptionId).get("center_id")));
    }

    /** 대표가 화면에서 본 계약 조건에 동의한다. 동의할 수 없으면 거절 문구 */
    public String agreeContract(long subscriptionId, long contractId, long ownerId) {
        Map<String, Object> s = lock(subscriptionId);
        if (!isOwnedBy(s, ownerId)) {
            return NOT_MY_CENTER_MESSAGE;
        }
        long centerId = num(s.get("center_id"));
        Map<String, Object> contract = currentContract(centerId);
        if (contract == null || num(contract.get("id")) != contractId) {
            return CONTRACT_CHANGED_MESSAGE;
        }
        if (!isAgreed(contract, ownerId)) {
            jdbc.sql("update center_contracts set agreed_at = :now, agreed_owner_id = :o, updated_at = :now where id = :id")
                    .param("now", now()).param("o", ownerId).param("id", contractId).update();
        }
        return null;
    }

    /** PHP CenterContractResource. 등록한 조건이 없으면 null */
    public Map<String, Object> contract(long centerId) {
        Map<String, Object> c = currentContract(centerId);
        if (c == null) {
            return null;
        }
        LocalDate startedOn = LocalDate.parse((String) c.get("usage_started_on"));
        int free = (int) num(c.get("free_months"));
        int discounted = (int) num(c.get("discount_months"));
        Long discount = numOrNull(c.get("discount_supply_amount"));
        long regular = num(c.get("regular_supply_amount"));
        List<Map<String, Object>> phases = new ArrayList<>();
        // 없는 구간은 뺀다. 정가 구간은 끝나는 날이 없다
        if (free != 0) {
            phases.add(phase("free", startedOn, 1, free, 0));
        }
        if (discounted != 0) {
            phases.add(phase("discount", startedOn, free + 1, discounted, discount == null ? 0 : discount));
        }
        phases.add(phase("regular", startedOn, free + discounted + 1, null, regular));

        boolean agreed = isAgreed(c, ownerIdOf(centerId));
        Map<String, Object> nextCharge = null;
        if (agreed) {
            // 처음 청구할 날. 동의하기 전에 시작한 달은 나중에도 청구하지 않는다
            LocalDate agreedOn = LocalDate.parse(((String) c.get("agreed_at")).substring(0, 10));
            LocalDate from = today().isAfter(agreedOn) ? today() : agreedOn;
            int month = free + 1;
            while (monthStartedOn(startedOn, month).isBefore(from)) {
                month++;
            }
            nextCharge = new LinkedHashMap<>();
            nextCharge.put("on", monthStartedOn(startedOn, month).toString());
            putAmounts(nextCharge, month <= free + discounted ? (discount == null ? 0 : discount) : regular);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", c.get("id"));
        out.put("usage_started_on", c.get("usage_started_on"));
        out.put("free_months", free);
        out.put("discount_months", discounted);
        out.put("discount_supply_amount", discount);
        out.put("regular_supply_amount", regular);
        out.put("phases", phases);
        out.put("agreed_at", agreed ? c.get("agreed_at") : null);
        out.put("next_charge", nextCharge);
        return out;
    }

    // 이용 n번째 달이 시작하는 날. 매번 시작일에서 계산해 31일에 시작한 계약이 2월을 지나며 28일로 밀리지 않는다 (plusMonths 는 달 끝으로 맞춘다)
    private static LocalDate monthStartedOn(LocalDate startedOn, int month) {
        return startedOn.plusMonths(month - 1L);
    }

    private static Map<String, Object> phase(String type, LocalDate startedOn, int firstMonth, Integer months, long supplyAmount) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", type);
        m.put("started_on", monthStartedOn(startedOn, firstMonth).toString());
        m.put("ended_on", months == null ? null : monthStartedOn(startedOn, firstMonth + months).minusDays(1).toString());
        putAmounts(m, supplyAmount);
        return m;
    }

    // 공급가액, 부가세(10%, 원 미만 반올림), 합계
    private static void putAmounts(Map<String, Object> m, long supplyAmount) {
        long tax = Math.round(supplyAmount / 10.0);
        m.put("supply_amount", supplyAmount);
        m.put("tax_amount", tax);
        m.put("amount", supplyAmount + tax);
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
            // 계약 조건이 있는 센터는 청구하지 않는다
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
