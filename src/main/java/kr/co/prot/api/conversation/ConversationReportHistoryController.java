package kr.co.prot.api.conversation;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.auth.Account;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.common.Dates;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 내가 한 대화 신고의 처리 내역 (회원앱, 트레이너앱). 접수했는지 관리자가 처리했는지만 보여 준다.
 * 최초 확인 시각, 조치 결과 문구, 이의제기는 아직 저장하지 않는다. 최근 순으로 50건씩, 더 있으면 has_more 와 next_before_id
 */
@RestController
public class ConversationReportHistoryController {

    /** 한 번에 주는 개수. 더 있으면 응답의 next_before_id 를 before_id 로 넘겨 이어 받는다 */
    private static final int PAGE = 50;

    private static final String LIST = """
            select r.id, r.conversation_id, r.reason, r.created_at, r.handled_at, %s as counterpart_name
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
