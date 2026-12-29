package kr.co.prot.api.owner;

import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.Map;
import kr.co.prot.api.auth.Account;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.common.FailedException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/** PHP Owner\SubscriptionController 의 cancel, undoCancel. 카드 등록과 결제(card, pay)는 토스라 PHP */
@RestController
public class OwnerSubscriptionController {

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final OwnerCenter ownerCenter;
    private final OwnerCenterView view;
    private final SubscriptionBilling billing;

    public OwnerSubscriptionController(JdbcClient jdbc, TransactionTemplate tx, OwnerCenter ownerCenter, OwnerCenterView view, SubscriptionBilling billing) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.ownerCenter = ownerCenter;
        this.view = view;
        this.billing = billing;
    }

    /** 해지 신청 */
    @PostMapping("/api/owner/subscription/cancel")
    Map<String, Object> cancel(HttpServletRequest request) {
        Account owner = CurrentAccount.get().orElseThrow();
        long centerId = ownerCenter.currentOrFail(owner, request.getHeader("X-Center-Id"));
        return respond(centerId, tx.execute(st -> billing.cancel(subscriptionOf(centerId), false, owner.id())));
    }

    /** 해지 취소 */
    @DeleteMapping("/api/owner/subscription/cancel")
    Map<String, Object> undoCancel(HttpServletRequest request) {
        Account owner = CurrentAccount.get().orElseThrow();
        long centerId = ownerCenter.currentOrFail(owner, request.getHeader("X-Center-Id"));
        return respond(centerId, tx.execute(st -> billing.undoCancel(subscriptionOf(centerId), owner.id())));
    }

    private long subscriptionOf(long centerId) {
        return jdbc.sql("select id from center_subscriptions where center_id = :c").param("c", centerId).query(Long.class).single();
    }

    private Map<String, Object> respond(long centerId, String rejected) {
        if (rejected != null) {
            throw new FailedException(rejected);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", view.subscription(centerId));
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }
}
