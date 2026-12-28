package kr.co.prot.api.notification;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.Rules;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\\PushTokenController, Api\\Trainer\\PushTokenController — 기기 토큰 등록과 지우기 */
@RestController
public class PushTokenController {

    private final JdbcClient jdbc;

    public PushTokenController(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @PostMapping("/api/push-tokens")
    Map<String, Object> store(@RequestBody(required = false) Map<String, Object> body) {
        return register("user", body);
    }

    @PostMapping("/api/trainer/push-tokens")
    Map<String, Object> trainerStore(@RequestBody(required = false) Map<String, Object> body) {
        return register("trainer", body);
    }

    @DeleteMapping("/api/push-tokens")
    Map<String, Object> destroy(@RequestBody(required = false) Map<String, Object> body) {
        return unregister("user", body);
    }

    @DeleteMapping("/api/trainer/push-tokens")
    Map<String, Object> trainerDestroy(@RequestBody(required = false) Map<String, Object> body) {
        return unregister("trainer", body);
    }

    // token 은 문자열이어야 한다. 숫자 0 이 통과하면 MySQL 이 남의 토큰을 같다고 본다
    private String token(Map<String, Object> body) {
        Map<String, String> params = new HashMap<>();
        if (body != null && body.get("token") instanceof String t) {
            params.put("token", t);
        } else if (body != null && body.get("token") != null) {
            params.put("token", "\u0000not-string");
        }
        Rules rules = new Rules(params, Map.of());
        if (params.containsKey("token") && params.get("token").equals("\u0000not-string")) {
            rules.addError("token", "token", ":attribute(은)는 문자열이어야 합니다.");
        } else {
            rules.required("token").string("token", 255);
        }
        rules.validate();
        return params.get("token");
    }

    private Map<String, Object> register(String morph, Map<String, Object> body) {
        String token = token(body);
        LocalDateTime now = LocalDateTime.now(Dates.SEOUL);
        jdbc.sql("insert into push_tokens (token, account_type, account_id, created_at, updated_at) values (:token, :t, :id, :now, :now) on duplicate key update account_type = values(account_type), account_id = values(account_id), updated_at = values(updated_at)")
                .param("token", token).param("t", morph).param("id", CurrentAccount.get().orElseThrow().id()).param("now", now).update();
        return NotificationController.ok();
    }

    private Map<String, Object> unregister(String morph, Map<String, Object> body) {
        String token = token(body);
        jdbc.sql("delete from push_tokens where account_type = :t and account_id = :id and token = :token")
                .param("t", morph).param("id", CurrentAccount.get().orElseThrow().id()).param("token", token).update();
        return NotificationController.ok();
    }
}
