package kr.co.prot.api.notification;

import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.auth.Account;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.ModelNotFoundException;
import kr.co.prot.api.common.Rules;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\MarketingCenterController — 지점별 광고 수신 (회원, 트레이너). 프로티 자체 광고(알림 설정의 프로모션)와 따로 받는다. 동의 상태는 지점을 적은 MARKETING 동의 기록이다 */
@RestController
public class MarketingCenterController {

    private static final List<String> PLATFORMS = List.of("IOS", "ANDROID", "WEB");
    private static final String NOT_LINKED = "연결된 헬스장이 아닙니다.";

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;

    public MarketingCenterController(JdbcClient jdbc, TransactionTemplate tx) {
        this.jdbc = jdbc;
        this.tx = tx;
    }

    @GetMapping("/api/marketing-centers")
    Map<String, Object> index() {
        return ok(list("user", "users"));
    }

    @GetMapping("/api/trainer/marketing-centers")
    Map<String, Object> trainerIndex() {
        return ok(list("trainer", "trainers"));
    }

    @PatchMapping("/api/marketing-centers/{center}")
    Map<String, Object> update(@PathVariable("center") String center, @RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        return change("user", "users", center, body, request);
    }

    @PatchMapping("/api/trainer/marketing-centers/{center}")
    Map<String, Object> trainerUpdate(@PathVariable("center") String center, @RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        return change("trainer", "trainers", center, body, request);
    }

    private Map<String, Object> change(String morph, String table, String centerText, Map<String, Object> body, HttpServletRequest request) {
        // 라우트 모델 바인딩: 없거나 지워진 센터는 검증보다 먼저 404
        Long centerId = centerText.matches("\\d{1,18}") ? Long.parseLong(centerText) : null;
        if (centerId == null || jdbc.sql("select count(*) from centers where id = :id and deleted_at is null").param("id", centerId).query(Long.class).single() == 0) {
            throw new ModelNotFoundException("App\\Models\\Center", centerText);
        }
        Map<String, String> params = new HashMap<>();
        if (body != null) {
            body.forEach((k, v) -> {
                if (v instanceof Boolean b) {
                    params.put(k, b ? "1" : "0");
                } else if (v != null) {
                    params.put(k, v.toString());
                }
            });
        }
        Rules rules = new Rules(params, Map.of("is_enabled", "is enabled")).required("is_enabled").bool("is_enabled");
        rules.validate();
        boolean enabled = "1".equals(params.get("is_enabled")) || "true".equalsIgnoreCase(params.get("is_enabled"));
        Account account = CurrentAccount.get().orElseThrow();
        String platform = request.getHeader("X-Client-Platform");
        Boolean linked = tx.execute(status -> {
            LocalDateTime now = LocalDateTime.now(Dates.SEOUL);
            // 계정 행을 잠가 같은 계정의 요청을 줄 세운다. 잠근 뒤에 읽는다 (REPEATABLE READ 스냅샷)
            jdbc.sql("select id from " + table + " where id = :id for update").param("id", account.id()).query().listOfRows();
            if (!centerIds(morph, account.id()).contains(centerId)) {
                return false;
            }
            long agreed = jdbc.sql("select count(*) from consent_records where account_type = :t and account_id = :id and document = 'MARKETING' and center_id = :c and withdrawn_at is null")
                    .param("t", morph).param("id", account.id()).param("c", centerId).query(Long.class).single();
            if (enabled && agreed == 0) {
                jdbc.sql("insert into consent_records (account_type, account_id, document, version, center_id, platform, agreed_at, created_at, updated_at) values (:t, :id, 'MARKETING', :v, :c, :p, :now, :now, :now)")
                        .param("v", kr.co.prot.api.common.ConsentVersions.of("MARKETING")).param("t", morph).param("id", account.id()).param("c", centerId).param("p", platform != null && PLATFORMS.contains(platform) ? platform : null, java.sql.Types.VARCHAR).param("now", now).update();
            }
            if (!enabled) {
                jdbc.sql("update consent_records set withdrawn_at = :now, updated_at = :now where account_type = :t and account_id = :id and document = 'MARKETING' and center_id = :c and withdrawn_at is null")
                        .param("t", morph).param("id", account.id()).param("c", centerId).param("now", now).update();
            }
            return true;
        });
        if (!Boolean.TRUE.equals(linked)) {
            throw new FailedException(NOT_LINKED);
        }
        return ok(list(morph, table));
    }

    // 회원은 연결한 지점(지워지지 않은 명부 행), 트레이너는 근무 중인(ACTIVE) 소속 지점
    private List<Long> centerIds(String morph, long accountId) {
        return "user".equals(morph)
                ? jdbc.sql("select center_id from center_users where user_id = :id and deleted_at is null").param("id", accountId).query(Long.class).list()
                : jdbc.sql("select center_id from center_trainers where trainer_id = :id and status = 'ACTIVE'").param("id", accountId).query(Long.class).list();
    }

    private List<Map<String, Object>> list(String morph, String table) {
        Account account = CurrentAccount.get().orElseThrow();
        List<Long> agreed = jdbc.sql("select center_id from consent_records where account_type = :t and account_id = :id and document = 'MARKETING' and center_id is not null and withdrawn_at is null")
                .param("t", morph).param("id", account.id()).query(Long.class).list();
        List<Long> ids = centerIds(morph, account.id());
        if (ids.isEmpty()) {
            return List.of();
        }
        return jdbc.sql("select id, name, contact from centers where id in (:ids) and deleted_at is null order by name").param("ids", ids).query().listOfRows().stream().map(c -> {
            Map<String, Object> m = new LinkedHashMap<>();
            long id = ((Number) c.get("id")).longValue();
            m.put("center_id", id);
            m.put("center_name", c.get("name"));
            m.put("center_contact", c.get("contact"));
            m.put("is_enabled", agreed.contains(id) ? 1 : 0);
            return m;
        }).toList();
    }

    private static Map<String, Object> ok(Object data) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", true);
        out.put("data", data);
        out.put("message", "성공적으로 처리되었습니다.");
        return out;
    }
}
