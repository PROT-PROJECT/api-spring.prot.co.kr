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
import org.springframework.web.bind.annotation.RestController;

/**
 * 내가 한 대화 신고의 처리 내역 (회원앱, 트레이너앱). 접수했는지 관리자가 처리했는지만 보여 준다.
 * 최초 확인 시각, 조치 결과 문구, 이의제기는 아직 저장하지 않는다
 */
@RestController
public class ConversationReportHistoryController {

    private static final String LIST = """
            select r.id, r.conversation_id, r.reason, r.created_at, r.handled_at, %s as counterpart_name
            from conversation_reports r join conversations c on c.id = r.conversation_id
            %s
            where r.%s = :me order by r.id desc limit 100""";

    private final JdbcClient jdbc;

    public ConversationReportHistoryController(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @GetMapping("/api/conversation-reports")
    Map<String, Object> memberReports() {
        return list(String.format(LIST, "t.name", "left join trainers t on t.id = c.trainer_id", "user_id"));
    }

    @GetMapping("/api/trainer/conversation-reports")
    Map<String, Object> trainerReports() {
        return list(String.format(LIST, "cu.name", "left join center_users cu on cu.id = c.center_user_id", "trainer_id"));
    }

    private Map<String, Object> list(String sql) {
        Account me = CurrentAccount.get().orElseThrow();
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : jdbc.sql(sql).param("me", me.id()).query().listOfRows()) {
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
        out.put("message", "성공적으로 처리되었습니다.");
        return out;
    }
}
