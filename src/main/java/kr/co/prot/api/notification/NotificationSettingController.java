package kr.co.prot.api.notification;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.auth.Account;
import kr.co.prot.api.auth.CurrentAccount;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\NotificationSettingController::index — 회원 알림설정 6항목 (NotificationSettingType::forUser) */
@RestController
public class NotificationSettingController {

    // 화면 순서
    private static final List<String> USER_TYPES = List.of("PUSH", "NEWS", "PROMOTION", "MESSAGE", "ATTENDANCE", "PT_REQUEST_RESULT");

    private final JdbcClient jdbc;

    public NotificationSettingController(JdbcClient jdbc) {
        this.jdbc = jdbc;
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
