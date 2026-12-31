package kr.co.prot.api.owner;

import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.Map;
import kr.co.prot.api.auth.Account;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.Rules;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** PHP Owner\SubscriptionController 의 cancel, undoCancel, contract, agreeContract. 카드 등록과 결제(card, pay)는 토스라 PHP */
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

    /** 지금 센터의 이용요금 계약 조건. 등록한 조건이 없으면 data 가 null 이다 */
    @GetMapping("/api/owner/subscription/contract")
    Map<String, Object> contract(HttpServletRequest request) {
        Account owner = CurrentAccount.get().orElseThrow();
        return ok(billing.contract(ownerCenter.currentOrFail(owner, request.getHeader("X-Center-Id"))));
    }

    /** 계약 조건의 금액과 일정에 동의. 화면에서 본 조건의 id 를 받아, 그 사이 조건이 바뀌면 동의를 받지 않는다 */
    @PostMapping("/api/owner/subscription/contract/agreement")
    Map<String, Object> agreeContract(@RequestBody(required = false) Map<String, Object> input, HttpServletRequest request) {
        // PHP 는 검증(422)이 지금 센터 확인(403)보다 먼저다. required|integer|min:1
        Rules r = Rules.ofBody(input, Map.of("contract_id", "계약 조건"));
        r.required("contract_id").integerBetween("contract_id", 1, Long.MAX_VALUE);
        // Laravel 은 integer 에 걸려도 min:1 을 따로 본다 (-1.5 는 오류 2개)
        String given = r.get("contract_id");
        if (given != null && !given.matches("[+-]?\\d{1,18}") && given.matches("[+-]?(\\d+(\\.\\d*)?|\\.\\d+)([eE][+-]?\\d+)?") && Double.parseDouble(given) < 1) {
            r.addErrorAlso("contract_id", "계약 조건", ":attribute(은)는 최소 1 이상이어야 합니다.");
        }
        r.validate();
        long contractId = Long.parseLong(r.get("contract_id").replaceFirst("^\\+", ""));
        Account owner = CurrentAccount.get().orElseThrow();
        long centerId = ownerCenter.currentOrFail(owner, request.getHeader("X-Center-Id"));
        long subscriptionId = subscriptionOf(centerId);
        String rejected = tx.execute(st -> billing.agreeContract(subscriptionId, contractId, owner.id()));
        if (rejected != null) {
            throw new FailedException(rejected);
        }
        return ok(billing.contract(centerId));
    }

    private long subscriptionOf(long centerId) {
        return jdbc.sql("select id from center_subscriptions where center_id = :c").param("c", centerId).query(Long.class).single();
    }

    private Map<String, Object> respond(long centerId, String rejected) {
        if (rejected != null) {
            throw new FailedException(rejected);
        }
        return ok(view.subscription(centerId));
    }

    private static Map<String, Object> ok(Object data) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", data);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }
}
