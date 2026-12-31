package kr.co.prot.api.owner;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.auth.Account;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.center.CenterService;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.Rules;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * 대표 계정 직접 탈퇴 (파트너 이용약관 제3조 4항). Spring 에만 있다.
 * 모든 지점의 이용 종료(또는 이관), 남은 이용 기간과 수업, 환불, 정산, 받는 중인 이관이 정리돼야 한다. 남은 일은 지점마다 알려 준다.
 * 지점과 그 기록은 그대로 두고 대표 계정만 soft delete 한다 (지운 대표의 토큰은 JwtAuthFilter 가 막고, 같은 번호의 재가입은 7일 막힌다).
 * 개인정보는 회원, 트레이너와 같이 7일 뒤에 지운다 (accounts:erase-withdrawn). 관리자가 지운 대표와 구분하려고 withdrawn_at 을 남긴다
 */
@RestController
public class OwnerWithdrawalController {

    // OwnerMemberController 의 USED 와 같다: 취소하지 않은 수업과 당일 취소는 쓴 횟수다
    private static final String USED = "(select count(*) from lessons l where l.pt_ticket_id = t.id and (l.status != 'CANCELED' or l.is_late_canceled = 1))";

    private final JdbcClient jdbc;
    private final CenterService centers;
    private final SubscriptionBilling billing;
    private final TransactionTemplate tx;
    private final BCryptPasswordEncoder bcrypt = new BCryptPasswordEncoder();

    public OwnerWithdrawalController(JdbcClient jdbc, CenterService centers, SubscriptionBilling billing, TransactionTemplate tx) {
        this.jdbc = jdbc;
        this.centers = centers;
        this.billing = billing;
        this.tx = tx;
    }

    @GetMapping("/api/owner/withdrawal")
    Map<String, Object> check() {
        List<Map<String, Object>> branches = branches(CurrentAccount.get().orElseThrow().id());
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("can_withdraw", clear(branches, CurrentAccount.get().orElseThrow().id()));
        data.put("incoming_transfers", incomingTransfers(CurrentAccount.get().orElseThrow().id()));
        data.put("branches", branches);
        return ok(data);
    }

    @PostMapping("/api/owner/withdrawal")
    Map<String, Object> withdraw(@RequestBody(required = false) Map<String, Object> body) {
        Map<String, Object> in = body == null ? Map.of() : body;
        Rules r = Rules.ofBody(in, Map.of("password", "비밀번호"));
        r.required("password");
        r.validate();
        Account owner = CurrentAccount.get().orElseThrow();
        // 웹은 multipart 로 보내서 true 가 "1" 로 온다 (JSON true 도 Rules 에서 "1" 이 된다)
        if (!"1".equals(r.get("confirm"))) {
            throw new FailedException("탈퇴 확인이 필요해요.");
        }
        List<Long> centerIds = jdbc.sql("select id from centers where owner_id = :o and deleted_at is null").param("o", owner.id()).query(Long.class).list();
        tx.executeWithoutResult(status -> {
            // 결제(PHP)나 지점 관리와 겹치지 않게 구독 → 지점 → 대표 순서로 잠근다. 잠금 읽기를 모두 먼저 해야 아래 확인이 최신 값을 본다
            if (!centerIds.isEmpty()) {
                jdbc.sql("select id from center_subscriptions where center_id in (:ids) order by id for update").param("ids", centerIds).query(Long.class).list();
                jdbc.sql("select id from centers where id in (:ids) order by id for update").param("ids", centerIds).query(Long.class).list();
            }
            String hash = jdbc.sql("select password from owners where id = :id and deleted_at is null for update").param("id", owner.id()).query(String.class).single();
            if (!(in.get("password") instanceof String raw) || !bcrypt.matches(raw, hash)) {
                throw new FailedException("비밀번호가 올바르지 않아요.");
            }
            if (!clear(branches(owner.id()), owner.id())) {
                throw new FailedException("남은 업무를 마친 뒤 탈퇴할 수 있어요.");
            }
            LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
            jdbc.sql("delete from push_tokens where account_type = 'owner' and account_id = :id").param("id", owner.id()).update();
            jdbc.sql("update owners set deleted_at = :now, withdrawn_at = :now, updated_at = :now where id = :id").param("now", now).param("id", owner.id()).update();
        });
        return ok(null);
    }

    @SuppressWarnings("unchecked")
    private boolean clear(List<Map<String, Object>> branches, long ownerId) {
        return incomingTransfers(ownerId) == 0 && branches.stream().allMatch(b -> ((List<Object>) b.get("reasons")).isEmpty());
    }

    private long incomingTransfers(long ownerId) {
        return jdbc.sql("select count(*) from center_transfers where to_owner_id = :o and status = 'REQUESTED'").param("o", ownerId).query(Long.class).single();
    }

    private List<Map<String, Object>> branches(long ownerId) {
        LocalDate today = LocalDate.now(Dates.SEOUL);
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> center : jdbc.sql("""
                select c.id, c.name, s.id subscription_id, cast(case when s.status = 'CANCEL_RESERVED' then s.period_ended_on else date(s.ended_at) end as char) ended_on, s.end_reason
                from centers c left join center_subscriptions s on s.center_id = c.id where c.owner_id = :o and c.deleted_at is null order by c.id""")
                .param("o", ownerId).query().listOfRows()) {
            long id = ((Number) center.get("id")).longValue();
            long members = count("select count(distinct m.center_user_id) from memberships m where m.center_id = :c and m.deleted_at is null and m.refunded_at is null and m.ended_on >= :today", id, today);
            long lessons = count("select coalesce(sum(greatest(cast(t.lesson_count as signed) - " + USED + ", 0)), 0) from pt_tickets t where t.center_id = :c and t.deleted_at is null and t.refunded_at is null and t.expired_on >= :today", id, today);
            long refunds = count("""
                    select count(*) from refund_records r join payments p on p.id = r.payment_id
                    where p.center_id = :c and p.status <> 'REFUNDED' and r.status in ('RECEIVED', 'REVIEWING')
                      and r.id = (select max(r2.id) from refund_records r2 where r2.payment_id = r.payment_id)""", id, null);
            // 정산을 쓴 적이 있는 지점(정산 설정, 지급률 설정, 확정 기록 중 하나)의, 차감됐거나 차감될 수업 가운데 확정하지 않은 것. 지급률을 안 정한 트레이너의 수업도 센다. 회원 이의 수업은 마감 대상이 아니라 뺀다
            long unsettled = count("""
                    select count(*) from lessons l
                    where l.center_id = :c
                      and (exists (select 1 from center_settlement_settings x where x.center_id = l.center_id)
                        or exists (select 1 from trainer_pay_settings x where x.center_id = l.center_id)
                        or exists (select 1 from settlement_items x where x.center_id = l.center_id))
                      and (l.is_late_canceled = 1 or (l.status = 'COMPLETED' and (l.member_confirm_status is null or l.member_confirm_status in ('PENDING', 'CONFIRMED', 'AUTO_CONFIRMED'))))
                      and not exists (select 1 from settlement_items i where i.lesson_id = l.id)""", id, null);
            long transfer = count("select count(*) from center_transfers where center_id = :c and status = 'REQUESTED'", id, null);
            List<Map<String, Object>> reasons = new ArrayList<>();
            if (centers.isUsable(id)) {
                reasons.add(reason("IN_USE", "이용 중인 지점이에요. 지점을 넘기거나 구독을 해지해 이용을 끝내 주세요."));
            }
            if ("PAYMENT_FAILED".equals(center.get("end_reason"))) {
                reasons.add(reason("UNPAID", "이용요금이 결제되지 않아 끝난 지점이에요. 프로티 고객센터에 문의해 주세요."));
            }
            if (center.get("subscription_id") != null && billing.hasConfirmingPayment(((Number) center.get("subscription_id")).longValue())) {
                reasons.add(reason("PAYMENT_CHECKING", SubscriptionBilling.CONFIRMING_MESSAGE));
            }
            if (members > 0) {
                reasons.add(reason("MEMBERS", "회원권 기간이 남은 회원 " + members + "명"));
            }
            if (lessons > 0) {
                reasons.add(reason("LESSONS", "남은 PT 수업 " + lessons + "회"));
            }
            if (refunds > 0) {
                reasons.add(reason("REFUNDS", "환불 처리 대기 " + refunds + "건"));
            }
            if (unsettled > 0) {
                reasons.add(reason("SETTLEMENT", "확정하지 않은 정산 수업 " + unsettled + "건. 월 정산에서 마감해 주세요(이번 달 수업은 다음 달에 마감할 수 있어요)"));
            }
            if (transfer > 0) {
                reasons.add(reason("TRANSFER", "새 대표의 확인을 기다리는 지점 이관"));
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("center_id", id);
            m.put("name", center.get("name"));
            m.put("ended_on", center.get("ended_on"));
            m.put("remaining_lessons", lessons);
            m.put("reasons", reasons);
            result.add(m);
        }
        return result;
    }

    private long count(String sql, long centerId, LocalDate today) {
        var query = jdbc.sql(sql).param("c", centerId);
        return (today == null ? query : query.param("today", today)).query(Long.class).single();
    }

    private static Map<String, Object> reason(String code, String message) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("code", code);
        m.put("message", message);
        return m;
    }

    private static Map<String, Object> ok(Object data) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", data);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }
}
