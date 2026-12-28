package kr.co.prot.api.auth;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import kr.co.prot.api.user.UserController;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.Rules;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * 번호 없는 회원(소셜 가입)이 휴대폰 인증을 마친 번호를 자기 계정에 저장한다 (Spring 전용).
 * contact_verifications 의 인증 기록(같은 번호, 회원용, 30분 안)을 잠그고 소비한 경우에만 저장한다. 같은 번호의 다른 회원이 있으면 거절한다 (병합하지 않는다).
 * 명부(center_users)와의 연결은 PHP 와 같이 헬스장을 고를 때(POST /api/center-users) 번호로 이어진다.
 */
@RestController
public class UserContactController {

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final SignInController verifier;
    private final UserController users;

    public UserContactController(JdbcClient jdbc, TransactionTemplate tx, SignInController verifier, UserController users) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.verifier = verifier;
        this.users = users;
    }

    @PostMapping("/api/users/me/contact")
    Map<String, Object> store(@RequestBody(required = false) Map<String, Object> body) {
        Rules rules = SignInController.newRules(body, "contact");
        SignInController.addContactRules(rules, body);
        rules.validate();
        String contact = rules.get("contact").replaceAll("[^0-9]", "");
        Account account = CurrentAccount.get().orElseThrow();
        tx.executeWithoutResult(st -> {
            Map<String, Object> me = jdbc.sql("select contact, deleted_at from users where id = :id for update").param("id", account.id()).query().listOfRows().get(0);
            if (me.get("contact") != null) {
                throw new FailedException("이미 휴대폰 번호가 등록되어 있습니다.");
            }
            if (jdbc.sql("select count(*) from users where contact = :c and id <> :id and (deleted_at is null or deleted_at > :since or suspended_at is not null)")
                    .param("c", contact).param("id", account.id()).param("since", LocalDateTime.now(Dates.SEOUL).minusDays(7)).query(Long.class).single() > 0) {
                throw new FailedException("이미 가입된 휴대폰 번호입니다.");
            }
            if (!verifier.consume(AccountType.USER, contact)) {
                throw new FailedException("휴대폰 인증을 완료해 주세요.");
            }
            jdbc.sql("update users set contact = :c, updated_at = :now where id = :id").param("c", contact).param("now", LocalDateTime.now(Dates.SEOUL).withNano(0)).param("id", account.id()).update();
        });
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", true);
        out.put("data", Map.of("user", users.resource(account, null)));
        out.put("message", "성공적으로 처리되었습니다.");
        return out;
    }
}
