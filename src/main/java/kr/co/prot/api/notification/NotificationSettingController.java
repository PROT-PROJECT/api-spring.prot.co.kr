package kr.co.prot.api.notification;

import kr.co.prot.api.common.ConsentVersions;
import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.auth.Account;
import kr.co.prot.api.auth.CurrentAccount;
import org.springframework.jdbc.core.simple.JdbcClient;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.Rules;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\NotificationSettingController::index — 회원 알림설정 6항목 (NotificationSettingType::forUser) */
@RestController
public class NotificationSettingController {

    // 화면 순서
    private static final List<String> USER_TYPES = List.of("PUSH", "NEWS", "PROMOTION", "MESSAGE", "ATTENDANCE", "PT_REQUEST_RESULT");

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;

    public NotificationSettingController(JdbcClient jdbc, TransactionTemplate tx) {
        this.jdbc = jdbc;
        this.tx = tx;
    }

    // 트레이너앱 화면 순서 (NotificationSettingType::forTrainer)
    private static final List<String> TRAINER_TYPES = List.of("PUSH", "NEWS", "PROMOTION", "MESSAGE", "ATTENDANCE", "PT_BOOKING");

    @GetMapping("/api/notification-settings")
    Map<String, Object> index() {
        return list("user", "users", USER_TYPES);
    }

    @GetMapping("/api/trainer/notification-settings")
    Map<String, Object> trainerIndex() {
        return list("trainer", "trainers", TRAINER_TYPES);
    }

    /** PHP NotificationSettingController::update — 항목 하나를 켜고 끈다. 프로모션은 마케팅 수신 동의 시각과 동의 기록을 바꾼다 */
    @PatchMapping("/api/notification-settings")
    Map<String, Object> update(@RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        return change("user", "users", USER_TYPES, body, request);
    }

    @PatchMapping("/api/trainer/notification-settings")
    Map<String, Object> trainerUpdate(@RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        return change("trainer", "trainers", TRAINER_TYPES, body, request);
    }

    private Map<String, Object> change(String morph, String table, List<String> types, Map<String, Object> body, HttpServletRequest request) {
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
        Rules rules = new Rules(params, Map.of("type", "유형", "is_enabled", "is enabled")).required("type").in("type", types).required("is_enabled").bool("is_enabled");
        rules.validate();
        Account user = CurrentAccount.get().orElseThrow();
        String type = params.get("type");
        boolean enabled = "1".equals(params.get("is_enabled"));
        if ("PROMOTION".equals(type)) {
            String platform = request.getHeader("X-Client-Platform");
            tx.executeWithoutResult(status -> {
                LocalDateTime now = LocalDateTime.now(Dates.SEOUL);
                boolean agreed = jdbc.sql("select marketing_agreed_at from " + table + " where id = :id for update").param("id", user.id()).query().listOfRows().get(0).get("marketing_agreed_at") != null;
                if (enabled && !agreed) {
                    jdbc.sql("update " + table + " set marketing_agreed_at = :now, updated_at = :now where id = :id").param("now", now).param("id", user.id()).update();
                    jdbc.sql("insert into consent_records (account_type, account_id, document, version, center_id, platform, agreed_at, created_at, updated_at) values (:t, :id, 'MARKETING', :v, null, :p, :now, :now, :now)")
                            .param("v", ConsentVersions.of("MARKETING")).param("t", morph).param("id", user.id()).param("p", platform != null && PLATFORMS.contains(platform) ? platform : null, java.sql.Types.VARCHAR).param("now", now).update();
                }
                if (!enabled && agreed) {
                    jdbc.sql("update " + table + " set marketing_agreed_at = null, updated_at = :now where id = :id").param("now", now).param("id", user.id()).update();
                    jdbc.sql("update consent_records set withdrawn_at = :now, updated_at = :now where account_type = :t and account_id = :id and document = 'MARKETING' and center_id is null and withdrawn_at is null")
                            .param("t", morph).param("id", user.id()).param("now", now).update();
                }
            });
        } else {
            LocalDateTime now = LocalDateTime.now(Dates.SEOUL);
            jdbc.sql("insert into notification_settings (account_type, account_id, type, is_enabled, created_at, updated_at) values (:t, :id, :type, :e, :now, :now) on duplicate key update is_enabled = values(is_enabled), updated_at = values(updated_at)")
                    .param("t", morph).param("id", user.id()).param("type", type).param("e", enabled ? 1 : 0).param("now", now).update();
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", true);
        out.put("data", list(morph, table, types).get("data"));
        out.put("message", "성공적으로 처리되었습니다.");
        return out;
    }

    private static final List<String> PLATFORMS = List.of("IOS", "ANDROID", "WEB");

    private Map<String, Object> list(String morph, String table, List<String> types) {
        Account user = CurrentAccount.get().orElseThrow();

        Map<String, Integer> saved = new LinkedHashMap<>();
        jdbc.sql("select type, is_enabled from notification_settings where account_type = '" + morph + "' and account_id = :id")
                .param("id", user.id())
                .query((rs, n) -> { saved.put(rs.getString("type"), rs.getInt("is_enabled")); return null; }).list();
        boolean marketingAgreed = jdbc.sql("select count(*) from " + table + " where id = :id and marketing_agreed_at is not null")
                .param("id", user.id()).query(Long.class).single() > 0;

        List<Map<String, Object>> items = new ArrayList<>();
        for (String type : types) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("type", type);
            // 프로모션은 마케팅 수신 동의 여부, 행이 없는 항목은 켜짐 (NotificationSetting::getListOf)
            m.put("is_enabled", "PROMOTION".equals(type) ? (marketingAgreed ? 1 : 0) : saved.getOrDefault(type, 1));
            items.add(m);
        }
        return Map.of("data", items);
    }
}
