package kr.co.prot.api.admin;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.FailedException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** PHP Admin\UserController, TrainerController, OwnerController 의 destroy — 계정 탈퇴 처리 (soft delete). 기기 토큰은 deleted 이벤트가 지운다 (ReceivesNotifications) */
@RestController
public class AdminWriteAccountController {

    private static final String OWNER_NOT_DELETABLE = "이용요금을 결제하고 있는 센터의 대표는 탈퇴 처리할 수 없습니다. 해지를 접수하고 이용이 끝난 뒤 처리해주세요.";

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;

    public AdminWriteAccountController(JdbcClient jdbc, TransactionTemplate tx) {
        this.jdbc = jdbc;
        this.tx = tx;
    }

    private static Map<String, Object> done() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", true);
        out.put("data", null);
        out.put("message", "성공적으로 처리되었습니다.");
        return out;
    }

    // 지워지지 않은 계정만 탈퇴 처리한다 (이미 탈퇴한 계정은 건드리지 않는다)
    private void withdraw(String table, String accountType, List<Long> ids, String extraSet) {
        LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
        List<Long> alive = jdbc.sql("select id from " + table + " where id in (:ids) and deleted_at is null order by id for update").param("ids", ids).query(Long.class).list();
        if (alive.isEmpty()) {
            return;
        }
        jdbc.sql("update " + table + " set " + extraSet + "deleted_at = :now, updated_at = :now where id in (:ids)").param("now", now).param("ids", alive).update();
        jdbc.sql("delete from push_tokens where account_type = :t and account_id in (:ids)").param("t", accountType).param("ids", alive).update();
    }

    @DeleteMapping("/api/admin/users")
    Map<String, Object> userDestroy(@RequestBody(required = false) Map<String, Object> body) {
        List<Long> ids = AdminCatalogController.validateIds(body);
        tx.executeWithoutResult(st -> withdraw("users", "user", ids, "withdraw_reason = null, "));
        return done();
    }

    @DeleteMapping("/api/admin/trainers")
    Map<String, Object> trainerDestroy(@RequestBody(required = false) Map<String, Object> body) {
        List<Long> ids = AdminCatalogController.validateIds(body);
        tx.executeWithoutResult(st -> withdraw("trainers", "trainer", ids, ""));
        return done();
    }

    /** 이용요금을 결제하고 있는 센터가 있는 대표가 한 명이라도 있으면 아무도 탈퇴 처리하지 않는다 (로그인할 수 없는 대표의 카드로 계속 결제되지 않게) */
    @DeleteMapping("/api/admin/owners")
    Map<String, Object> ownerDestroy(@RequestBody(required = false) Map<String, Object> body) {
        List<Long> ids = AdminCatalogController.validateIds(body);
        // 트랜잭션의 첫 조회가 구독 행을 잠그는 조회여야 기다리는 사이 시작된 결제를 본다. 그래서 센터는 트랜잭션 밖에서 읽는다
        List<Long> centerIds = jdbc.sql("select id from centers where owner_id in (:ids)").param("ids", ids).query(Long.class).list();
        // lock-order-ok: 첫 문장이 구독 행 잠금이고, 그 뒤 일반 SELECT 는 그 잠금이 지키는 결제 행만 읽는다. 뒤따르는 잠금(회원 행)은 읽은 값에 쓰이지 않는다
        Boolean deleted = tx.execute(st -> {
            List<Map<String, Object>> subs = centerIds.isEmpty() ? List.of() : jdbc.sql("select * from center_subscriptions where center_id in (:ids) order by id for update").param("ids", centerIds).query().listOfRows();
            for (Map<String, Object> s : subs) {
                boolean paying = ((Number) s.get("is_exempt")).intValue() != 1 && List.of("ACTIVE", "PAST_DUE", "CANCEL_RESERVED").contains(s.get("status"));
                boolean confirming = jdbc.sql("select count(*) from subscription_payments where center_subscription_id = :s and status = 'CONFIRMING'").param("s", s.get("id")).query(Long.class).single() > 0;
                if (paying || confirming) {
                    return false;
                }
            }
            // ponytail: 토스 빌링키 삭제가 Spring 에 없다. 카드가 남은 구독은 쓰기 전에 501 로 막는다 (PHP 는 큐로 빌링키를 지운다). 토스 이전 때 여기서 지운다
            if (subs.stream().anyMatch(s -> s.get("billing_key") != null)) {
                throw new kr.co.prot.api.common.NotInSpringException("토스 빌링키 삭제가 아직 Spring 에 없습니다");
            }
            LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
            for (Map<String, Object> s : subs) {
                jdbc.sql("update center_subscriptions set updated_at = if(monthly_price is null, updated_at, :now), monthly_price = null where id = :id").param("now", now).param("id", s.get("id")).update();
            }
            withdraw("owners", "owner", ids, "");
            return true;
        });
        if (!deleted) {
            throw new FailedException(OWNER_NOT_DELETABLE);
        }
        return done();
    }
}
