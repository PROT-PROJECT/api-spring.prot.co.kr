package kr.co.prot.api.admin;

import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.ModelNotFoundException;
import kr.co.prot.api.common.Paginator;
import kr.co.prot.api.common.Rules;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\\Admin\\ConversationController 의 index, show (원문 보기, 배정, 신고 처리는 PHP) */
@RestController
public class AdminConversationController {

    private static final Map<String, String> ATTRS = Map.ofEntries(
            Map.entry("per_page", "페이지 크기"), Map.entry("word", "검색어"), Map.entry("type", "유형"), Map.entry("started_at", "시작일"), Map.entry("ended_at", "종료일"),
            Map.entry("order_by", "정렬 기준"), Map.entry("order_direction", "정렬 방향"), Map.entry("assignee", "담당자"), Map.entry("report_status", "report status"));

    private final JdbcClient jdbc;
    private final AdminCenterController centers;
    private final AdminAccountController accounts;
    private final AdminMemberController members;

    public AdminConversationController(org.springframework.transaction.support.TransactionTemplate tx, JdbcClient jdbc, AdminCenterController centers, AdminAccountController accounts, AdminMemberController members) {
        this.tx = tx;
        this.jdbc = jdbc;
        this.centers = centers;
        this.accounts = accounts;
        this.members = members;
    }

    private static long id(Object v) {
        return ((Number) v).longValue();
    }

    private boolean isHoliday(java.time.LocalDateTime t) {
        java.time.DayOfWeek d = t.getDayOfWeek();
        return d == java.time.DayOfWeek.SATURDAY || d == java.time.DayOfWeek.SUNDAY
                || jdbc.sql("select count(*) from holidays where date = :d").param("d", t.toLocalDate()).query(Long.class).single() > 0;
    }

    /** PHP ConversationReport::getFirstCheckDueAt — 영업일 24시간, 쉬는 날 접수는 다음 영업일 0시부터 센다 */
    private java.time.LocalDateTime firstCheckDueAt(java.time.LocalDateTime reportedAt) {
        java.time.LocalDateTime started = reportedAt;
        while (isHoliday(started)) {
            started = started.toLocalDate().plusDays(1).atStartOfDay();
        }
        java.time.LocalDateTime due = started.plusDays(1);
        while (isHoliday(due)) {
            due = due.plusDays(1);
        }
        return due;
    }

    private static Object ts(Object v) {
        return v instanceof java.sql.Timestamp t ? t.toLocalDateTime() : v;
    }

    private List<Map<String, Object>> render(List<Map<String, Object>> rows, boolean detail) {
        List<Long> cuIds = rows.stream().filter(r -> r.get("center_user_id") != null).map(r -> id(r.get("center_user_id"))).distinct().toList();
        Map<Long, Map<String, Object>> cu = members.membersOf(cuIds);
        Map<Long, Map<String, Object>> trainers = accounts.nested("trainer", rows.stream().filter(r -> r.get("trainer_id") != null).map(r -> id(r.get("trainer_id"))).distinct().toList(), false);
        Map<Long, Map<String, Object>> admins = AdminBoardController.admins(jdbc, rows.stream().filter(r -> r.get("assigned_admin_id") != null).map(r -> id(r.get("assigned_admin_id"))).distinct().toList());
        Map<Long, Map<String, Object>> users = new HashMap<>();
        if (detail) {
            List<Long> userIds = cu.values().stream().filter(m -> m.get("user_id") != null).map(m -> id(m.get("user_id"))).distinct().toList();
            users = accounts.nested("user", userIds, true);
        }
        Map<Long, Map<String, Object>> cache = new HashMap<>();
        long me = CurrentAccount.get().orElseThrow().id();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            long cid = id(r.get("id"));
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", cid);
            m.put("type", r.get("type"));
            m.put("center_id", id(r.get("center_id")));
            m.put("center_user_id", r.get("center_user_id") == null ? null : id(r.get("center_user_id")));
            m.put("trainer_id", r.get("trainer_id") == null ? null : id(r.get("trainer_id")));
            m.put("created_at", Dates.isoUtc(Dates.plain(ts(r.get("created_at")))));
            m.put("center", cache.computeIfAbsent(id(r.get("center_id")), centers::embedded));
            Map<String, Object> member = r.get("center_user_id") == null ? null : cu.get(id(r.get("center_user_id")));
            if (member != null && detail) {
                member = new LinkedHashMap<>(member);
                member.put("user", member.get("user_id") == null ? null : users.get(id(member.get("user_id"))));
            }
            m.put("center_user", member);
            m.put("trainer", r.get("trainer_id") == null ? null : trainers.get(id(r.get("trainer_id"))));
            if (detail) {
                m.put("reports", reports(cid));
                m.put("message_count", id(r.get("message_count")));
            } else {
                m.put("report_count", id(r.get("report_count")));
                m.put("pending_report_count", id(r.get("pending_report_count")));
            }
            Long assigned = r.get("assigned_admin_id") == null ? null : id(r.get("assigned_admin_id"));
            m.put("assigned_admin", assigned == null ? null : admins.get(assigned));
            m.put("can_view_original", assigned != null && assigned == me && id(r.get("pending_report_count")) > 0 ? 1 : 0);
            out.add(m);
        }
        return out;
    }

    private List<Map<String, Object>> reports(long conversationId) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : jdbc.sql("""
                select r.*, u.name as user_name, t.name as trainer_name from conversation_reports r
                left join users u on u.id = r.user_id left join trainers t on t.id = r.trainer_id
                where r.conversation_id = :c order by r.id desc""").param("c", conversationId).query().listOfRows()) {
            boolean byUser = r.get("user_id") != null;
            String name = (String) (byUser ? r.get("user_name") : r.get("trainer_name"));
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id(r.get("id")));
            m.put("reason", r.get("reason"));
            m.put("reporter_type", byUser ? "user" : "trainer");
            m.put("reporter_name", byUser && name != null && !"알 수 없음".equals(name) ? AdminAccountController.maskName(name) : name);
            m.put("handled_at", Dates.plain(ts(r.get("handled_at"))));
            m.put("created_at", Dates.isoUtc(Dates.plain(ts(r.get("created_at")))));
            m.put("first_check_due_at", firstCheckDueAt((java.time.LocalDateTime) ts(r.get("created_at"))).format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
            out.add(m);
        }
        return out;
    }

    private static final String SELECT = """
            t.*, (select count(*) from conversation_reports r where r.conversation_id = t.id) as report_count,
            (select count(*) from conversation_reports r where r.conversation_id = t.id and r.handled_at is null) as pending_report_count,
            (select count(*) from messages m where m.conversation_id = t.id) as message_count""";

    @GetMapping("/api/admin/conversations")
    Map<String, Object> index(@RequestParam Map<String, String> params, HttpServletRequest request) {
        Rules rules = new Rules(params, ATTRS).integerBetween("center_id", Integer.MIN_VALUE, Integer.MAX_VALUE)
                .in("type", List.of("USER_TRAINER", "OWNER_USER", "OWNER_TRAINER")).in("report_status", List.of("PENDING", "HANDLED")).in("assignee", List.of("me", "unassigned"))
                .string("word", 50).date("started_at").date("ended_at").afterOrEqual("ended_at", "started_at")
                .in("order_by", List.of("id", "created_at")).in("order_direction", List.of("asc", "desc"))
                .integerBetween("page", 1, Integer.MAX_VALUE).integerBetween("per_page", 1, Integer.MAX_VALUE);
        rules.validate();
        Map<String, Object> bind = new HashMap<>();
        StringBuilder w = new StringBuilder(" where 1 = 1");
        if (rules.filled("center_id")) {
            w.append(" and t.center_id = :c");
            bind.put("c", Long.parseLong(rules.get("center_id").trim()));
        }
        if (rules.filled("type")) {
            w.append(" and t.type = :type");
            bind.put("type", rules.get("type"));
        }
        if (rules.filled("report_status")) {
            String pending = "exists (select 1 from conversation_reports r where r.conversation_id = t.id and r.handled_at is null)";
            w.append("PENDING".equals(rules.get("report_status")) ? " and " + pending
                    : " and exists (select 1 from conversation_reports r where r.conversation_id = t.id) and not " + pending);
        }
        if (rules.filled("assignee")) {
            if ("me".equals(rules.get("assignee"))) {
                w.append(" and t.assigned_admin_id = :me");
                bind.put("me", CurrentAccount.get().orElseThrow().id());
            } else {
                w.append(" and t.assigned_admin_id is null");
            }
        }
        if (rules.filled("word")) {
            w.append(" and (exists (select 1 from center_users cu where cu.id = t.center_user_id and cu.name = :word) or exists (select 1 from trainers x where x.id = t.trainer_id and x.name like :like))");
            bind.put("word", rules.get("word"));
            bind.put("like", "%" + rules.get("word") + "%");
        }
        if (rules.filled("started_at")) {
            w.append(" and t.created_at >= :from");
            bind.put("from", AdminMemberController.day(rules.get("started_at")).atStartOfDay());
        }
        if (rules.filled("ended_at")) {
            w.append(" and t.created_at <= :to");
            bind.put("to", AdminMemberController.day(rules.get("ended_at")).atTime(23, 59, 59));
        }
        String order = " order by t.created_at desc, t.id desc";
        if (rules.filled("order_by")) {
            String dir = "asc".equals(rules.get("order_direction")) ? "asc" : "desc";
            String col = rules.get("order_by");
            order = " order by t.`" + col + "` " + dir + ("id".equals(col) ? "" : ", t.id " + dir);
        }
        int perPage = rules.filled("per_page") ? Integer.parseInt(rules.get("per_page")) : 10;
        int page = Paginator.pageOf(params.get("page"));
        long total = jdbc.sql("select count(*) from conversations t" + w).params(bind).query(Long.class).single();
        List<Map<String, Object>> rows = jdbc.sql("select " + SELECT + " from conversations t" + w + order + " limit :limit offset :offset").params(bind)
                .param("limit", perPage).param("offset", (long) (page - 1) * perPage).query().listOfRows();
        return Paginator.of(render(rows, false), total, page, perPage, request.getRequestURL().toString());
    }

    @GetMapping("/api/admin/conversations/{id}")
    Map<String, Object> show(@PathVariable("id") String idText) {
        List<Map<String, Object>> found = idText.matches("\\d{1,18}")
                ? jdbc.sql("select " + SELECT + " from conversations t where t.id = :id").param("id", Long.parseLong(idText)).query().listOfRows() : List.of();
        if (found.isEmpty()) {
            throw new ModelNotFoundException("App\\Models\\Conversation", idText);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", render(found, true).get(0));
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }

    private final org.springframework.transaction.support.TransactionTemplate tx;

    @org.springframework.web.bind.annotation.PatchMapping("/api/admin/conversations/{id}/assignee")
    Map<String, Object> assign(@PathVariable("id") String idText, @org.springframework.web.bind.annotation.RequestBody(required = false) Map<String, Object> body) {
        List<Map<String, Object>> found = idText.matches("\\d{1,18}") ? jdbc.sql("select id from conversations where id = :id").param("id", Long.parseLong(idText)).query().listOfRows() : List.of();
        if (found.isEmpty()) {
            throw new ModelNotFoundException("App\\Models\\Conversation", idText);
        }
        long id = ((Number) found.get(0).get("id")).longValue();
        String rejected = AdminBoardController.assignAdmin(jdbc, tx, "conversations", id, body,
                "exists (select 1 from conversation_reports cr where cr.conversation_id = t.id and cr.handled_at is null)", "처리할 신고가 없습니다.");
        if (rejected != null) {
            throw new kr.co.prot.api.common.FailedException(rejected);
        }
        return show(String.valueOf(id));
    }
}
