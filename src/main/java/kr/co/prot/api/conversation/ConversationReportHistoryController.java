package kr.co.prot.api.conversation;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.auth.Account;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.Rules;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 내가 한 대화 신고의 처리 내역 (회원앱, 트레이너앱)과 이의제기. 처리 상태와 관리자가 안내한 결과를 보여 준다.
 * 결과를 안내받고 7일 안에 한 번 이의를 제기할 수 있고, 그 신고는 다시 처리 전이 된다. 최근 순으로 50건씩, 더 있으면 has_more 와 next_before_id
 */
@RestController
public class ConversationReportHistoryController {

    /** 한 번에 주는 개수. 더 있으면 응답의 next_before_id 를 before_id 로 넘겨 이어 받는다 */
    private static final int PAGE = 50;

    private static final int APPEAL_DAYS = 7;

    private static final String LIST = """
            select r.id, r.conversation_id, r.reason, r.created_at, r.handled_at, r.result_message, r.result_notified_at, r.appeal_reason, r.appealed_at,
                   r.appeal_result_message, r.appeal_result_notified_at, %s as counterpart_name
            from conversation_reports r join conversations c on c.id = r.conversation_id
            left join centers ce on ce.id = c.center_id
            left join owners o on o.id = ce.owner_id
            %s
            where r.%s = :me and (:before is null or r.id < :before) order by r.id desc limit %d""";

    private final JdbcClient jdbc;

    public ConversationReportHistoryController(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @GetMapping("/api/conversation-reports")
    Map<String, Object> memberReports(@RequestParam Map<String, String> params) {
        // 트레이너와의 대화는 트레이너 이름, 대표와의 대화는 그 헬스장 대표 이름
        return list(String.format(LIST, "case when c.type = 'USER_TRAINER' then t.name else o.name end", "left join trainers t on t.id = c.trainer_id", "user_id", PAGE + 1), params);
    }

    @GetMapping("/api/trainer/conversation-reports")
    Map<String, Object> trainerReports(@RequestParam Map<String, String> params) {
        // 회원과의 대화는 회원 이름, 대표와의 대화는 그 헬스장 대표 이름
        return list(String.format(LIST, "case when c.type = 'USER_TRAINER' then cu.name else o.name end", "left join center_users cu on cu.id = c.center_user_id", "trainer_id", PAGE + 1), params);
    }

    @PostMapping("/api/conversation-reports/{id}/appeal")
    Map<String, Object> memberAppeal(@PathVariable("id") String idText, @RequestBody(required = false) Map<String, Object> body) {
        return appeal("user_id", idText, body);
    }

    @PostMapping("/api/trainer/conversation-reports/{id}/appeal")
    Map<String, Object> trainerAppeal(@PathVariable("id") String idText, @RequestBody(required = false) Map<String, Object> body) {
        return appeal("trainer_id", idText, body);
    }

    private Map<String, Object> appeal(String owner, String idText, Map<String, Object> body) {
        Map<String, Object> in = body == null ? Map.of() : body;
        Rules rules = Rules.ofBody(in, Map.of("reason", "이의 사유"));
        if (in.get("reason") != null && !(in.get("reason") instanceof String)) {
            rules.addError("reason", "이의 사유", ":attribute(은)는 문자열이어야 합니다.");
        } else {
            rules.required("reason").string("reason", 1000);
        }
        rules.validate();
        long id = idText.matches("\\d{1,18}") ? Long.parseLong(idText) : -1;
        LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
        // 처리 전으로 되돌리면 담당자 목록, 원문 열람 신청, 메시지 보존이 새 신고처럼 다시 동작한다
        int updated = jdbc.sql("update conversation_reports set appeal_reason = :reason, appealed_at = :now, handled_at = null, updated_at = :now where id = :id and " + owner
                        + " = :me and result_notified_at >= :since and appealed_at is null")
                .param("reason", rules.get("reason")).param("now", now).param("id", id).param("me", CurrentAccount.get().orElseThrow().id())
                .param("since", now.minusDays(APPEAL_DAYS)).update();
        if (updated == 0) {
            throw new FailedException("이의를 제기할 수 없는 신고입니다.");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", true);
        out.put("data", null);
        out.put("message", "성공적으로 처리되었습니다.");
        return out;
    }

    private Map<String, Object> list(String sql, Map<String, String> params) {
        Account me = CurrentAccount.get().orElseThrow();
        String raw = params.get("before_id");
        Long before = raw != null && raw.matches("\\d{1,18}") ? Long.parseLong(raw) : null;
        List<Map<String, Object>> rows = jdbc.sql(sql).param("me", me.id()).param("before", before, java.sql.Types.BIGINT).query().listOfRows();
        boolean more = rows.size() > PAGE;
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : rows.subList(0, Math.min(rows.size(), PAGE))) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r.get("id"));
            m.put("conversation_id", r.get("conversation_id"));
            m.put("reason", r.get("reason"));
            m.put("status", r.get("handled_at") == null ? "RECEIVED" : "HANDLED");
            m.put("counterpart_name", r.get("counterpart_name"));
            m.put("created_at", Dates.isoUtc(String.valueOf(r.get("created_at"))));
            m.put("handled_at", Dates.plain(r.get("handled_at")));
            for (String column : List.of("result_message", "result_notified_at", "appeal_reason", "appealed_at", "appeal_result_message", "appeal_result_notified_at")) {
                Object value = r.get(column);
                m.put(column, Dates.plain(value instanceof java.sql.Timestamp t ? t.toLocalDateTime() : value));
            }
            LocalDateTime notified = r.get("result_notified_at") instanceof java.sql.Timestamp t ? t.toLocalDateTime() : (LocalDateTime) r.get("result_notified_at");
            boolean canAppeal = notified != null && r.get("appealed_at") == null && !notified.plusDays(APPEAL_DAYS).isBefore(LocalDateTime.now(Dates.SEOUL));
            m.put("can_appeal", canAppeal);
            m.put("appeal_until", canAppeal ? Dates.plain(notified.plusDays(APPEAL_DAYS)) : null);
            items.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", true);
        out.put("data", items);
        out.put("has_more", more);
        out.put("next_before_id", more ? items.get(items.size() - 1).get("id") : null);
        out.put("message", "성공적으로 처리되었습니다.");
        return out;
    }
}
