package kr.co.prot.api.admin;

import jakarta.servlet.http.HttpServletRequest;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.ModelNotFoundException;
import kr.co.prot.api.common.Paginator;
import kr.co.prot.api.common.Rules;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\\Admin\\LessonController 의 index, show (수정은 PHP) */
@RestController
public class AdminLessonController {

    private static final Map<String, String> ATTRS = Map.ofEntries(
            Map.entry("per_page", "페이지 크기"), Map.entry("status", "상태"), Map.entry("started_at", "시작일"), Map.entry("ended_at", "종료일"),
            Map.entry("order_by", "정렬 기준"), Map.entry("order_direction", "정렬 방향"));
    private static final String USED = "(select count(*) from lessons l where l.pt_ticket_id = p.id and (l.status != 'CANCELED' or l.is_late_canceled = 1))";

    private final JdbcClient jdbc;
    private final AdminAccountController accounts;
    private final AdminMemberController members;

    public AdminLessonController(JdbcClient jdbc, AdminAccountController accounts, AdminMemberController members) {
        this.jdbc = jdbc;
        this.accounts = accounts;
        this.members = members;
    }

    private static long id(Object v) {
        return ((Number) v).longValue();
    }

    private static int asInt(Object v) {
        return v instanceof Boolean b ? (b ? 1 : 0) : ((Number) v).intValue();
    }

    private List<Map<String, Object>> render(List<Map<String, Object>> rows, boolean detail) {
        Map<Long, Map<String, Object>> cu = members.membersOf(rows.stream().map(r -> id(r.get("center_user_id"))).distinct().toList());
        Map<Long, Map<String, Object>> trainers = accounts.nested("trainer", rows.stream().map(r -> id(r.get("trainer_id"))).distinct().toList(), false);
        LocalDateTime now = LocalDateTime.now(Dates.SEOUL);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            String status = (String) r.get("status");
            LocalDateTime startedAt = (LocalDateTime) r.get("started_at");
            LocalDateTime endedAt = (LocalDateTime) r.get("ended_at");
            LocalDateTime pausedAt = (LocalDateTime) r.get("paused_at");
            Long elapsed = startedAt == null ? null : Math.max(0, Math.max(0, Duration.between(startedAt, pausedAt != null ? pausedAt : endedAt != null ? endedAt : now).getSeconds()) - id(r.get("paused_seconds")));
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id(r.get("id")));
            m.put("center_user_id", id(r.get("center_user_id")));
            m.put("trainer_id", id(r.get("trainer_id")));
            m.put("pt_ticket_id", r.get("pt_ticket_id") == null ? null : id(r.get("pt_ticket_id")));
            m.put("round", r.get("round") == null ? null : ((Number) r.get("round")).intValue());
            m.put("scheduled_started_at", Dates.plain(r.get("scheduled_started_at")));
            m.put("scheduled_ended_at", Dates.plain(r.get("scheduled_ended_at")));
            m.put("started_at", Dates.plain(startedAt));
            m.put("ended_at", Dates.plain(endedAt));
            m.put("paused_at", Dates.plain(pausedAt));
            m.put("elapsed_seconds", elapsed);
            m.put("confirmed_at", Dates.plain(r.get("confirmed_at")));
            m.put("status", status);
            m.put("is_start_missed", "SCHEDULED".equals(status) && !((LocalDateTime) r.get("scheduled_ended_at")).isAfter(now) ? 1 : 0);
            m.put("is_late_canceled", asInt(r.get("is_late_canceled")));
            m.put("duration_minutes", startedAt == null || endedAt == null ? null : elapsed / 60);
            m.put("satisfaction", r.get("satisfaction"));
            m.put("center_user", cu.get(id(r.get("center_user_id"))));
            m.put("trainer", trainers.get(id(r.get("trainer_id"))));
            if (detail) {
                m.put("pt_ticket", r.get("pt_ticket_id") == null ? null : ticket(id(r.get("pt_ticket_id"))));
                m.put("journal", journal(id(r.get("id"))));
            }
            out.add(m);
        }
        return out;
    }

    private Map<String, Object> ticket(long ticketId) {
        List<Map<String, Object>> rows = jdbc.sql("select p.*, " + USED + " as used_count from pt_tickets p where p.id = :id").param("id", ticketId).query().listOfRows();
        if (rows.isEmpty()) {
            return null;
        }
        Map<String, Object> r = rows.get(0);
        int lessons = ((Number) r.get("lesson_count")).intValue();
        int used = ((Number) r.get("used_count")).intValue();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id(r.get("id")));
        m.put("center_user_id", id(r.get("center_user_id")));
        m.put("trainer_id", id(r.get("trainer_id")));
        m.put("name", r.get("name"));
        m.put("type", r.get("type"));
        m.put("lesson_count", lessons);
        m.put("lesson_minutes", ((Number) r.get("lesson_minutes")).intValue());
        m.put("price", id(r.get("price")));
        m.put("started_on", ((java.sql.Date) r.get("started_on")).toLocalDate().toString());
        m.put("expired_on", ((java.sql.Date) r.get("expired_on")).toLocalDate().toString());
        m.put("refunded_at", Dates.plain(r.get("refunded_at") instanceof java.sql.Timestamp t ? t.toLocalDateTime() : r.get("refunded_at")));
        m.put("used_count", used);
        m.put("remaining_count", lessons - used);
        return m;
    }

    private Map<String, Object> journal(long lessonId) {
        List<Map<String, Object>> rows = jdbc.sql("select id, lesson_id, written_at from lesson_journals where lesson_id = :id").param("id", lessonId).query().listOfRows();
        if (rows.isEmpty()) {
            return null;
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id(rows.get(0).get("id")));
        m.put("lesson_id", id(rows.get(0).get("lesson_id")));
        m.put("written_at", Dates.plain(rows.get(0).get("written_at")));
        return m;
    }

    @GetMapping("/api/admin/lessons")
    Map<String, Object> index(@RequestParam Map<String, String> params, HttpServletRequest request) {
        Rules rules = new Rules(params, ATTRS).integerBetween("center_id", Integer.MIN_VALUE, Integer.MAX_VALUE).integerBetween("trainer_id", Integer.MIN_VALUE, Integer.MAX_VALUE)
                .integerBetween("center_user_id", Integer.MIN_VALUE, Integer.MAX_VALUE).in("status", List.of("SCHEDULED", "IN_PROGRESS", "COMPLETED", "CANCELED"))
                .date("started_at").date("ended_at").afterOrEqual("ended_at", "started_at")
                .in("order_by", List.of("id", "scheduled_started_at")).in("order_direction", List.of("asc", "desc"))
                .integerBetween("page", 1, Integer.MAX_VALUE).integerBetween("per_page", 1, Integer.MAX_VALUE);
        rules.validate();
        Map<String, Object> bind = new HashMap<>();
        StringBuilder w = new StringBuilder(" where 1 = 1");
        for (String f : List.of("center_id", "trainer_id", "center_user_id")) {
            if (rules.filled(f)) {
                w.append(" and t.").append(f).append(" = :").append(f);
                bind.put(f, Long.parseLong(rules.get(f).trim()));
            }
        }
        if (rules.filled("status")) {
            w.append(" and t.status = :status");
            bind.put("status", rules.get("status"));
        }
        if (rules.filled("started_at")) {
            w.append(" and t.scheduled_started_at >= :from");
            bind.put("from", AdminMemberController.day(rules.get("started_at")).atStartOfDay());
        }
        if (rules.filled("ended_at")) {
            w.append(" and t.scheduled_started_at <= :to");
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
        long total = jdbc.sql("select count(*) from lessons t" + w).params(bind).query(Long.class).single();
        List<Map<String, Object>> rows = jdbc.sql("select t.* from lessons t" + w + order + " limit :limit offset :offset").params(bind)
                .param("limit", perPage).param("offset", (long) (page - 1) * perPage).query().listOfRows();
        return Paginator.of(render(rows, false), total, page, perPage, request.getRequestURL().toString());
    }

    @GetMapping("/api/admin/lessons/{id}")
    Map<String, Object> show(@PathVariable("id") String idText) {
        List<Map<String, Object>> found = idText.matches("\\d{1,18}")
                ? jdbc.sql("select * from lessons where id = :id").param("id", Long.parseLong(idText)).query().listOfRows() : List.of();
        if (found.isEmpty()) {
            throw new ModelNotFoundException("App\\Models\\Lesson", idText);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", render(found, true).get(0));
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }
}
