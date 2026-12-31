package kr.co.prot.api.owner;

import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDateTime;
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
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * 같은 사업자 안의 지점 대표 이관 (PHP 에 없는 기능). 지금 대표가 요청하고 새 대표가 확인하면 옮긴다.
 * 받을 수 있는 계정은 같은 사업자번호의 지점을 이미 가진 대표뿐이다 (사업자가 바뀌는 이관은 법률 검토 뒤 본사가 한다).
 * 잠금 순서는 관리자 지점 삭제와 같이 구독, 센터, 대표(id 순)다
 */
@RestController
public class CenterTransferController {

    public static final String NO_RECEIVER = "같은 사업자번호의 지점이 있는 대표 계정을 찾을 수 없어요. 휴대폰 번호를 확인해 주세요.";
    static final String ALREADY_REQUESTED = "이 지점은 이미 이관 확인을 기다리고 있어요.";
    static final String NOT_PENDING = "처리할 수 있는 이관 요청이 아니에요.";
    static final String CENTER_CHANGED = "확인하신 지점과 지금 지점이 달라요. 화면을 새로 고친 뒤 다시 시도해 주세요.";

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final OwnerCenter ownerCenter;
    private final CenterService centers;
    private final SubscriptionBilling billing;

    public CenterTransferController(JdbcClient jdbc, TransactionTemplate tx, OwnerCenter ownerCenter, CenterService centers, SubscriptionBilling billing) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.ownerCenter = ownerCenter;
        this.centers = centers;
        this.billing = billing;
    }

    /** 내가 보냈거나 받은 요청. 최근 것부터 20개와 아직 답하지 않은 요청 */
    @GetMapping("/api/owner/center-transfers")
    Map<String, Object> index() {
        long me = CurrentAccount.get().orElseThrow().id();
        List<Map<String, Object>> rows = jdbc.sql("""
                select t.id, t.center_id, c.name center_name, f.name from_name, o.name to_name, if(t.to_owner_id = :me, o.email, null) to_email, concat(left(o.contact, 3), '-••••-', right(o.contact, 4)) to_contact, t.status,
                       if(t.to_owner_id = :me, 1, 0) is_received,
                       date_format(t.created_at, '%Y-%m-%d %H:%i') requested_at, date_format(t.responded_at, '%Y-%m-%d %H:%i') responded_at
                from center_transfers t join centers c on c.id = t.center_id join owners f on f.id = t.from_owner_id join owners o on o.id = t.to_owner_id
                where (t.from_owner_id = :me or t.to_owner_id = :me)
                  and (t.status = 'REQUESTED' or t.id >= coalesce((select min(r.id) from (select id from center_transfers where from_owner_id = :me or to_owner_id = :me order by id desc limit 20) r), 0))
                order by t.id desc""")
                .param("me", me).query().listOfRows();
        return success(rows);
    }

    /** 지금 지점의 이관 요청 */
    @PostMapping("/api/owner/center-transfers")
    Map<String, Object> store(@RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        Rules rules = Rules.ofBody(body == null ? Map.of() : body, Map.of("contact", "새 대표 휴대폰", "email", "새 대표 이메일", "center_id", "지점"));
        // 예전 화면은 email 을 보낸다
        boolean byEmail = rules.filled("email") && !rules.filled("contact");
        String key = byEmail ? "email" : "contact";
        rules.required(key).string(key, 255);
        rules.integerBetween("center_id", 1, Long.MAX_VALUE);
        rules.validate();
        Account owner = CurrentAccount.get().orElseThrow();
        long centerId = ownerCenter.currentOrFail(owner, request.getHeader("X-Center-Id"));
        // 화면의 확인창에서 본 지점을 같이 보내면 지금 지점과 같은지 본다 (확인창을 연 사이 다른 지점으로 바꾼 경우). 안 보내면 지금 지점
        if (rules.filled("center_id") && Long.parseLong(rules.get("center_id").replaceFirst("^\\+", "")) != centerId) {
            throw new FailedException(CENTER_CHANGED);
        }
        // 이 경로는 받는 대표를 위해 이용 제한에서 뺐으므로 보내는 쪽은 여기서 확인한다
        if (!centers.isUsable(centerId)) {
            throw new FailedException("이용요금을 결제한 뒤 이용하실 수 있습니다.");
        }
        // lock-order-ok: 뒤의 받는 대표 for share 는 최신 값을 읽고 그 결과만 쓴다
        tx.executeWithoutResult(s -> {
            Map<String, Object> center = lockCenter(centerId);
            if (num(center.get("owner_id")) != owner.id()) {
                throw new FailedException(OwnerCenter.NOT_SELECTED);
            }
            if (jdbc.sql("select count(*) from center_transfers where center_id = :c and status = 'REQUESTED'").param("c", centerId).query(Long.class).single() > 0) {
                throw new FailedException(ALREADY_REQUESTED);
            }
            List<Long> receiver = jdbc.sql("""
                    select o.id from owners o where o.%s = :e and o.deleted_at is null and o.id != :me
                      and exists (select 1 from centers c where c.owner_id = o.id and c.deleted_at is null and c.business_number = :b)""".formatted(key))
                    .param("e", byEmail ? rules.get("email").strip() : rules.get("contact").replaceAll("[^0-9]", "")).param("me", owner.id()).param("b", center.get("business_number")).query(Long.class).list();
            // owners.contact 에는 유일 제약이 없어 둘 이상이면 누구인지 알 수 없다
            if (receiver.size() != 1) {
                throw new FailedException(NO_RECEIVER);
            }
            // 받는 대표가 그사이 탈퇴하지 않게 잠그고 다시 확인한다 (잠금 읽기는 최신 값을 본다)
            if (jdbc.sql("select id from owners where id = :r and deleted_at is null for share").param("r", receiver.get(0)).query(Long.class).optional().isEmpty()) {
                throw new FailedException(NO_RECEIVER);
            }
            LocalDateTime now = now();
            jdbc.sql("insert into center_transfers (center_id, from_owner_id, to_owner_id, status, created_at, updated_at) values (:c, :f, :t, 'REQUESTED', :now, :now)")
                    .param("c", centerId).param("f", owner.id()).param("t", receiver.get(0)).param("now", now).update();
        });
        return success(null);
    }

    /** 새 대표의 확인. 요청한 뒤 바뀐 것이 있을 수 있어 잠근 뒤 모두 다시 확인한다 */
    @PatchMapping("/api/owner/center-transfers/{id}/accept")
    Map<String, Object> accept(@PathVariable("id") String idText) {
        long me = CurrentAccount.get().orElseThrow().id();
        Map<String, Object> found = find(idText, me);
        if (num(found.get("to_owner_id")) != me) {
            throw new FailedException(NOT_PENDING);
        }
        long id = num(found.get("id"));
        long centerId = num(found.get("center_id"));
        long from = num(found.get("from_owner_id"));
        tx.executeWithoutResult(s -> {
            List<Long> subscription = jdbc.sql("select id from center_subscriptions where center_id = :c for update").param("c", centerId).query(Long.class).list();
            Map<String, Object> center = lockCenter(centerId);
            jdbc.sql("select id from owners where id in (:ids) order by id for update").param("ids", List.of(from, me)).query(Long.class).list();
            if (!"REQUESTED".equals(lockStatus(id)) || num(center.get("owner_id")) != from) {
                throw new FailedException(NOT_PENDING);
            }
            long qualified = jdbc.sql("""
                    select count(*) from owners o where o.id = :me and o.deleted_at is null
                      and exists (select 1 from centers c where c.owner_id = o.id and c.deleted_at is null and c.business_number = :b)""")
                    .param("me", me).param("b", center.get("business_number")).query(Long.class).single();
            if (qualified == 0) {
                throw new FailedException(NO_RECEIVER);
            }
            if (!subscription.isEmpty() && billing.hasConfirmingPayment(subscription.get(0))) {
                throw new FailedException(SubscriptionBilling.CONFIRMING_MESSAGE);
            }
            LocalDateTime now = now();
            // 이전 대표의 카드로는 더 결제하지 않는다. 이용 기간과 결제일은 그대로고, 새 대표가 카드를 등록할 때까지 정기결제는 결제 실패로 다뤄진다 (PHP).
            // 토스에 남은 이전 대표의 빌링키는 여기서 지우지 못한다 (실제 카드 결제를 열기 전에 지우는 방법이 필요하다)
            jdbc.sql("""
                    update center_subscriptions set updated_at = if(billing_key is null and card_company is null and card_number is null, updated_at, :now),
                           billing_key = null, card_company = null, card_number = null where center_id = :c""")
                    .param("now", now).param("c", centerId).update();
            jdbc.sql("update centers set owner_id = :o, updated_at = :now where id = :c").param("o", me).param("now", now).param("c", centerId).update();
            // 이전 대표가 보고 있던 지점이면 남은 지점으로 바꾼다. 저장된 지점은 소유를 확인하지 않고 쓰는 곳이 있다 (OwnerCenter.responded)
            Long next = jdbc.sql("select min(id) from centers where owner_id = :o and deleted_at is null").param("o", from)
                    .query((rs, n) -> rs.getObject(1) == null ? null : rs.getLong(1)).list().get(0);
            jdbc.sql("update owners set center_id = :next, updated_at = :now where id = :o and center_id = :c")
                    .param("next", next, java.sql.Types.BIGINT).param("now", now).param("o", from).param("c", centerId).update();
            jdbc.sql("update owners set center_id = :c, updated_at = :now where id = :o").param("c", centerId).param("now", now).param("o", me).update();
            // 이전 대표의 알림함에 남은 이 지점 알림은 회원 이름을 담고 있어 지운다
            jdbc.sql("delete from notifications where account_type = 'owner' and account_id = :o and notifiable_type = 'center' and notifiable_id = :c")
                    .param("o", from).param("c", centerId).update();
            respond(id, "ACCEPTED", now);
        });
        return success(null);
    }

    /** 보낸 대표의 취소, 받은 대표의 거절 */
    @PatchMapping("/api/owner/center-transfers/{id}/close")
    Map<String, Object> close(@PathVariable("id") String idText) {
        long me = CurrentAccount.get().orElseThrow().id();
        Map<String, Object> found = find(idText, me);
        long id = num(found.get("id"));
        tx.executeWithoutResult(s -> {
            // 지점이 삭제됐어도 대기 중인 요청은 취소, 거절할 수 있어야 한다 (수락만 지점이 살아 있어야 한다)
            jdbc.sql("select id from centers where id = :c for update").param("c", num(found.get("center_id"))).query(Long.class).list();
            if (!"REQUESTED".equals(lockStatus(id))) {
                throw new FailedException(NOT_PENDING);
            }
            respond(id, num(found.get("from_owner_id")) == me ? "CANCELED" : "DECLINED", now());
        });
        return success(null);
    }

    private Map<String, Object> find(String idText, long me) {
        List<Map<String, Object>> found = idText.matches("\\d{1,18}")
                ? jdbc.sql("select * from center_transfers where id = :id and (from_owner_id = :me or to_owner_id = :me)").param("id", Long.parseLong(idText)).param("me", me).query().listOfRows()
                : List.of();
        if (found.isEmpty()) {
            throw new FailedException(NOT_PENDING);
        }
        return found.get(0);
    }

    private Map<String, Object> lockCenter(long centerId) {
        List<Map<String, Object>> center = jdbc.sql("select owner_id, business_number from centers where id = :c and deleted_at is null for update").param("c", centerId).query().listOfRows();
        if (center.isEmpty()) {
            throw new FailedException(NOT_PENDING);
        }
        return center.get(0);
    }

    private String lockStatus(long id) {
        return jdbc.sql("select status from center_transfers where id = :id for update").param("id", id).query(String.class).single();
    }

    private void respond(long id, String status, LocalDateTime now) {
        jdbc.sql("update center_transfers set status = :s, responded_at = :now, updated_at = :now where id = :id").param("s", status).param("now", now).param("id", id).update();
    }

    private static Map<String, Object> success(Object data) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", data);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }

    private static long num(Object v) {
        return ((Number) v).longValue();
    }

    private static LocalDateTime now() {
        return LocalDateTime.now(Dates.SEOUL).withNano(0);
    }
}
