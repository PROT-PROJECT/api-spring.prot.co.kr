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
 * 내가 한 대화 신고와 후기 신고의 처리 내역 (회원앱, 트레이너앱)과 이의제기. 처리 상태와 관리자가 안내한 결과, 사유를 보여 준다.
 * 결과를 안내받고 7일 안에 한 번 이의를 제기할 수 있고, 그 신고는 다시 처리 전이 된다. 대화 신고는 최근 순으로 50건씩, 더 있으면 has_more 와 next_before_id.
 * 후기 신고는 첫 쪽에만 review_reports 로 붙인다. 처리 전에 후기가 삭제된 신고(review_id 가 빔)는 끝난 것으로 보여 주고 이의를 받지 않는다
 */
@RestController
public class ConversationReportHistoryController {

    /** 한 번에 주는 개수. 더 있으면 응답의 next_before_id 를 before_id 로 넘겨 이어 받는다 */
    private static final int PAGE = 50;

    private static final int APPEAL_DAYS = 7;

    // ponytail: 후기 신고는 최근 100건만 보여 준다. 그보다 많이 신고하는 사람이 생기면 대화 신고처럼 나눠 준다
    private static final int REVIEW_REPORTS = 100;

    private static final String DELETED_MESSAGE = "신고하신 후기가 삭제되었어요.";
    private static final String DELETED_REASON = "후기가 삭제되어 따로 조치하지 않고 신고를 끝냈어요.";

    private static final List<String> RESULT_COLUMNS = List.of("result_message", "result_reason", "result_notified_at", "appeal_reason", "appealed_at",
            "appeal_result_message", "appeal_result_reason", "appeal_result_notified_at");

    private static final String LIST = """
            select r.id, r.conversation_id, r.reason, r.created_at, r.first_checked_at, r.handled_at, r.result_message, r.result_reason, r.result_notified_at, r.appeal_reason, r.appealed_at,
                   r.appeal_result_message, r.appeal_result_reason, r.appeal_result_notified_at, %s as counterpart_name
            from conversation_reports r join conversations c on c.id = r.conversation_id
            left join centers ce on ce.id = c.center_id
            left join owners o on o.id = ce.owner_id
            %s
            where r.%s = :me and (:before is null or r.id < :before) order by r.id desc limit %d""";

    private static final String REVIEW_LIST = """
            select r.id, r.review_id, r.created_at, r.first_checked_at, r.handled_at, r.result_message, r.result_reason, r.result_notified_at, r.appeal_reason, r.appealed_at,
                   r.appeal_result_message, r.appeal_result_reason, r.appeal_result_notified_at, t.name as trainer_name
            from review_reports r left join reviews v on v.id = r.review_id left join trainers t on t.id = v.trainer_id
            where r.%s = :me order by r.id desc limit %d""";

    private final JdbcClient jdbc;

    public ConversationReportHistoryController(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @GetMapping("/api/conversation-reports")
    Map<String, Object> memberReports(@RequestParam Map<String, String> params) {
        // 트레이너와의 대화는 트레이너 이름, 대표와의 대화는 그 헬스장 대표 이름
        return list(String.format(LIST, "case when c.type = 'USER_TRAINER' then t.name else o.name end", "left join trainers t on t.id = c.trainer_id", "user_id", PAGE + 1), "user_id", params);
    }

    @GetMapping("/api/trainer/conversation-reports")
    Map<String, Object> trainerReports(@RequestParam Map<String, String> params) {
        // 회원과의 대화는 회원 이름, 대표와의 대화는 그 헬스장 대표 이름
        return list(String.format(LIST, "case when c.type = 'USER_TRAINER' then cu.name else o.name end", "left join center_users cu on cu.id = c.center_user_id", "trainer_id", PAGE + 1), "trainer_id", params);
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
        Rules rules = Rules.ofBody(in, Map.of("reason", "이의 사유", "target", "신고 종류"));
        if (in.get("reason") != null && !(in.get("reason") instanceof String)) {
            rules.addError("reason", "이의 사유", ":attribute(은)는 문자열이어야 합니다.");
        } else {
            rules.required("reason").string("reason", 1000);
        }
        rules.in("target", List.of("CONVERSATION", "REVIEW"));
        rules.validate();
        long id = idText.matches("\\d{1,18}") ? Long.parseLong(idText) : -1;
        LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
        // 처리 전으로 되돌리면 담당자 목록, 원문 열람 신청, 메시지 보존이 새 신고처럼 다시 동작한다
        // 화면의 '후기 신고'는 target 으로 가린다 (번호는 표마다 따로 매긴다). 삭제된 후기의 신고는 다시 열지 않는다
        boolean review = "REVIEW".equals(in.get("target"));
        int updated = jdbc.sql("update " + (review ? "review_reports" : "conversation_reports") + " set appeal_reason = :reason, appealed_at = :now, handled_at = null, updated_at = :now where id = :id and " + owner
                        + " = :me and result_notified_at >= :since and appealed_at is null" + (review ? " and review_id is not null" : ""))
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

    private Map<String, Object> list(String sql, String owner, Map<String, String> params) {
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
            m.put("counterpart_name", r.get("counterpart_name"));
            putProgress(m, r, false);
            items.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", true);
        out.put("data", items);
        out.put("has_more", more);
        out.put("next_before_id", more ? items.get(items.size() - 1).get("id") : null);
        if (before == null) {
            out.put("review_reports", reviewReports(owner, me.id()));
        }
        out.put("message", "성공적으로 처리되었습니다.");
        return out;
    }

    private List<Map<String, Object>> reviewReports(String owner, long me) {
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : jdbc.sql(String.format(REVIEW_LIST, owner, REVIEW_REPORTS)).param("me", me).query().listOfRows()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r.get("id"));
            m.put("review_id", r.get("review_id"));
            m.put("trainer_name", r.get("trainer_name"));
            putProgress(m, r, r.get("review_id") == null);
            items.add(m);
        }
        return items;
    }

    // 접수, 처리, 이의제기의 공통 칸
    private static void putProgress(Map<String, Object> m, Map<String, Object> r, boolean isDeleted) {
        boolean closedByDeletion = isDeleted && r.get("handled_at") == null;
        m.put("status", r.get("handled_at") == null && !closedByDeletion ? "RECEIVED" : "HANDLED");
        m.put("created_at", Dates.isoUtc(String.valueOf(r.get("created_at"))));
        m.put("first_checked_at", plain(r.get("first_checked_at")));
        m.put("handled_at", plain(r.get("handled_at")));
        for (String column : RESULT_COLUMNS) {
            m.put(column, plain(r.get(column)));
        }
        if (closedByDeletion) {
            String answer = r.get("appealed_at") == null ? "result_" : "appeal_result_";
            m.put(answer + "message", DELETED_MESSAGE);
            m.put(answer + "reason", DELETED_REASON);
        }
        LocalDateTime notified = r.get("result_notified_at") instanceof java.sql.Timestamp t ? t.toLocalDateTime() : (LocalDateTime) r.get("result_notified_at");
        boolean canAppeal = !isDeleted && notified != null && r.get("appealed_at") == null && !notified.plusDays(APPEAL_DAYS).isBefore(LocalDateTime.now(Dates.SEOUL));
        m.put("can_appeal", canAppeal);
        m.put("appeal_until", canAppeal ? Dates.plain(notified.plusDays(APPEAL_DAYS)) : null);
    }

    private static Object plain(Object value) {
        return Dates.plain(value instanceof java.sql.Timestamp t ? t.toLocalDateTime() : value);
    }
}
