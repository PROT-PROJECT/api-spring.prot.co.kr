package kr.co.prot.api.ptbooking;

import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.auth.Account;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.Rules;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\CancelRuleChangeController — 센터가 요청한 기존 이용권의 취소 규정 변경에 회원이 답한다. 답하지 않거나 거절하면 기존 규정이 유지된다 */
@RestController
public class CancelRuleChangeController {

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;

    public CancelRuleChangeController(JdbcClient jdbc, TransactionTemplate tx) {
        this.jdbc = jdbc;
        this.tx = tx;
    }

    private static final String MINE = " exists (select 1 from center_users cu where cu.id = t.center_user_id and cu.user_id = :u and cu.deleted_at is null)";

    @GetMapping("/api/cancel-rule-changes")
    Map<String, Object> index() {
        Account user = CurrentAccount.get().orElseThrow();
        LocalDate today = LocalDate.now(Dates.SEOUL);
        List<Map<String, Object>> rows = jdbc.sql("""
                select t.*, c.name as center_name, c.contact as center_contact from pt_tickets t join centers c on c.id = t.center_id and c.deleted_at is null
                where t.deleted_at is null and t.cancel_change is not null and t.refunded_at is null and t.started_on <= :today and t.expired_on >= :today
                  and (select count(*) from lessons l where l.pt_ticket_id = t.id and (l.status != 'CANCELED' or l.is_late_canceled = 1)) < t.lesson_count and""" + MINE + " order by t.id")
                .param("u", user.id()).param("today", today).query().listOfRows();
        List<Map<String, Object>> data = new java.util.ArrayList<>();
        for (Map<String, Object> t : rows) {
            Map<String, Object> change = CancelChange.parse(t.get("cancel_change"));
            if (change.containsKey("answered_at") && change.get("answered_at") != null) {
                continue;
            }
            Map<String, Object> current = new LinkedHashMap<>();
            current.put("cancel_policy", t.get("cancel_policy"));
            current.put("cancel_hours", t.get("cancel_hours") == null ? null : ((Number) t.get("cancel_hours")).intValue());
            Object restorable = t.get("is_restorable");
            current.put("is_restorable", restorable instanceof Boolean b ? (b ? 1 : 0) : restorable == null ? 0 : ((Number) restorable).intValue());
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("pt_ticket_id", ((Number) t.get("id")).longValue());
            m.put("name", t.get("name"));
            m.put("center_name", t.get("center_name"));
            m.put("center_contact", t.get("center_contact"));
            m.put("current", current);
            m.put("change", change);
            data.add(m);
        }
        return ok(data);
    }

    @PatchMapping("/api/pt-tickets/{id}/cancel-rule-change")
    Map<String, Object> update(@PathVariable("id") String idText, @RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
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
        Rules rules = new Rules(params, Map.of("is_agreed", "is agreed")).required("is_agreed").bool("is_agreed");
        rules.validate();
        boolean agreed = "1".equals(params.get("is_agreed")) || "true".equalsIgnoreCase(params.get("is_agreed"));
        Account user = CurrentAccount.get().orElseThrow();
        String platform = request.getHeader("X-Client-Platform");
        Long id = idText.matches("\\d{1,18}") ? Long.parseLong(idText) : null;
        Boolean answered = tx.execute(status -> {
            // 첫 문장이 이용권 행 잠금이다 (잠금 읽기가 스냅샷을 잡지 않으므로 기다린 뒤 최신 값을 읽는다)
            List<Map<String, Object>> locked = id == null ? List.of() : jdbc.sql("select t.* from pt_tickets t where t.id = :id and t.deleted_at is null and" + MINE + " for update")
                    .param("id", id).param("u", user.id()).query().listOfRows();
            if (locked.isEmpty() || locked.get(0).get("cancel_change") == null) {
                return false;
            }
            Map<String, Object> change = CancelChange.parse(locked.get(0).get("cancel_change"));
            if (change.containsKey("answered_at") && change.get("answered_at") != null) {
                return false;
            }
            LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
            change.put("is_agreed", agreed ? 1 : 0);
            change.put("answered_at", now.format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
            jdbc.sql("update pt_tickets set cancel_change = :c, updated_at = :now where id = :id").param("c", CancelChange.toJson(change)).param("now", now).param("id", id).update();
            if (agreed) {
                jdbc.sql("insert into consent_records (account_type, account_id, document, version, center_id, platform, agreed_at, created_at, updated_at) values ('user', :u, 'PT_CANCEL_RULE', :v, :c, :p, :now, :now, :now)")
                        .param("v", kr.co.prot.api.common.ConsentVersions.of("PT_CANCEL_RULE")).param("u", user.id()).param("c", ((Number) locked.get(0).get("center_id")).longValue())
                        .param("p", platform != null && List.of("IOS", "ANDROID", "WEB").contains(platform) ? platform : null, java.sql.Types.VARCHAR).param("now", now).update();
            }
            return true;
        });
        if (!Boolean.TRUE.equals(answered)) {
            throw new FailedException("답할 수 있는 변경 요청이 없습니다.");
        }
        return ok(null);
    }

    private static Map<String, Object> ok(Object data) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", true);
        out.put("data", data);
        out.put("message", "성공적으로 처리되었습니다.");
        return out;
    }
}
