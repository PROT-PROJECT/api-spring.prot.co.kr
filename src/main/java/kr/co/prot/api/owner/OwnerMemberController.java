package kr.co.prot.api.owner;

import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.Paginator;
import kr.co.prot.api.common.Rules;
import kr.co.prot.api.trainer.TrainerSummaries;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\Owner\CenterUserController 의 summary, index (회원 관리 표) */
@RestController
public class OwnerMemberController {

    private static final List<String> STATUSES = List.of("ACTIVE", "EXPIRING", "EXPIRED", "DORMANT");
    private static final String USED = "(select count(*) from lessons l where l.pt_ticket_id = t.id and (l.status != 'CANCELED' or l.is_late_canceled = 1))";

    private final JdbcClient jdbc;
    private final OwnerCenter ownerCenter;
    private final OwnerMemberView members;
    private final OwnerPaymentView payments;
    private final TrainerSummaries trainers;

    public OwnerMemberController(JdbcClient jdbc, OwnerCenter ownerCenter, OwnerMemberView members, OwnerPaymentView payments, TrainerSummaries trainers) {
        this.jdbc = jdbc;
        this.ownerCenter = ownerCenter;
        this.members = members;
        this.payments = payments;
        this.trainers = trainers;
    }

    // 상태 계산에 쓰는 값을 붙인 회원 목록 (CenterUser::scopeWithAliveValues, withUserStatusValues)
    private static final String BASE = """
            select cu.*,
              (exists (select 1 from memberships m where m.center_user_id = cu.id and m.deleted_at is null and m.refunded_at is null and m.started_on <= :today and m.ended_on >= :today)
               or exists (select 1 from pt_tickets t where t.center_user_id = cu.id and t.deleted_at is null and t.refunded_at is null and t.started_on <= :today and t.expired_on >= :today and %1$s < t.lesson_count)) as alive,
              (exists (select 1 from memberships m where m.center_user_id = cu.id and m.deleted_at is null and m.refunded_at is null and m.ended_on > :expiring)
               or exists (select 1 from pt_tickets t where t.center_user_id = cu.id and t.deleted_at is null and t.refunded_at is null and t.expired_on > :expiring and %1$s < t.lesson_count)) as ends_after,
              (select max(ci.checked_in_on) from check_ins ci where ci.center_user_id = cu.id) as last_in
            from center_users cu where cu.center_id = :c and cu.deleted_at is null""".formatted(USED);

    private static String statusWhere(String status) {
        String visited = "coalesce(x.last_in, x.joined_on) <= :dormant";
        return switch (status) {
            case "EXPIRED" -> "x.alive = 0";
            case "EXPIRING" -> "x.alive = 1 and x.ends_after = 0";
            case "DORMANT" -> "x.alive = 1 and x.ends_after = 1 and " + visited;
            default -> "x.alive = 1 and x.ends_after = 1 and not (" + visited + ")";
        };
    }

    @GetMapping("/api/owner/center-users")
    Map<String, Object> index(@RequestParam Map<String, String> params, HttpServletRequest request) {
        Rules rules = new Rules(params, Map.of("per_page", "페이지 크기", "status", "상태", "word", "검색어"))
                .in("status", STATUSES).string("word", 50).integerBetween("page", 1, Integer.MAX_VALUE).integerBetween("per_page", 1, Integer.MAX_VALUE);
        rules.validate();
        long centerId = ownerCenter.currentOrFail(CurrentAccount.get().orElseThrow(), request.getHeader("X-Center-Id"));
        LocalDate today = LocalDate.now(Dates.SEOUL);
        Map<String, Object> bind = new HashMap<>();
        bind.put("c", centerId);
        bind.put("today", today);
        bind.put("expiring", today.plusDays(7));
        bind.put("dormant", today.minusDays(14));
        String base = BASE + (rules.filled("word") ? " and cu.name like :word" : "");
        if (rules.filled("word")) {
            bind.put("word", "%" + rules.get("word") + "%");
        }
        String where = rules.filled("status") ? " where " + statusWhere(rules.get("status")) : "";
        int perPage = rules.filled("per_page") ? Integer.parseInt(rules.get("per_page")) : 10;
        int page = Paginator.pageOf(params.get("page"));
        long total = jdbc.sql("select count(*) from (" + base + ") x" + where).params(bind).query(Long.class).single();
        List<Map<String, Object>> rows = jdbc.sql("select x.* from (" + base + ") x" + where + " order by x.joined_on desc, x.id desc limit :limit offset :offset")
                .params(bind).param("limit", perPage).param("offset", (long) (page - 1) * perPage).query().listOfRows();
        List<Long> ids = rows.stream().map(r -> ((Number) r.get("id")).longValue()).toList();
        Map<Long, Map<String, Object>> resources = members.byIds(ids);
        Map<Long, Long> checkInCount = new HashMap<>();
        Map<Long, Object> lastAt = new HashMap<>();
        Map<Long, Map<String, Object>> memberships = new HashMap<>();
        Map<Long, Map<String, Object>> tickets = new HashMap<>();
        if (!ids.isEmpty()) {
            for (Map<String, Object> r : jdbc.sql("select center_user_id, count(*) as n, max(checked_in_at) as last_at from check_ins where center_user_id in (:ids) group by center_user_id").param("ids", ids).query().listOfRows()) {
                long id = ((Number) r.get("center_user_id")).longValue();
                checkInCount.put(id, ((Number) r.get("n")).longValue());
                lastAt.put(id, r.get("last_at"));
            }
            for (Map<String, Object> m : jdbc.sql("select * from memberships where center_user_id in (:ids) and deleted_at is null and refunded_at is null and started_on <= :today order by ended_on, id")
                    .param("ids", ids).param("today", today).query().listOfRows()) {
                memberships.put(((Number) m.get("center_user_id")).longValue(), m); // 종료일이 가장 늦은 것이 남는다
            }
            List<Map<String, Object>> ticketRows = jdbc.sql("select t.*, " + USED + " as used_count from pt_tickets t where t.center_user_id in (:ids) and t.deleted_at is null and t.refunded_at is null and t.started_on <= :today and t.expired_on >= :today and " + USED + " < t.lesson_count order by t.expired_on desc, t.id desc")
                    .param("ids", ids).param("today", today).query().listOfRows();
            for (Map<String, Object> t : ticketRows) {
                tickets.put(((Number) t.get("center_user_id")).longValue(), t); // 만료일이 가장 빠른 것이 남는다
            }
        }
        Map<Long, Map<String, Object>> payByTicket = payments.byTicketIds(tickets.values().stream().map(t -> ((Number) t.get("id")).longValue()).toList());
        Map<Long, Map<String, Object>> trainerById = trainers.byIdsWithContact(tickets.values().stream().map(t -> ((Number) t.get("trainer_id")).longValue()).distinct().toList());
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            long id = ((Number) r.get("id")).longValue();
            Map<String, Object> m = new LinkedHashMap<>(resources.get(id));
            Object user = m.remove("__user");
            m.put("status", statusOf(r, today));
            m.put("check_in_count", checkInCount.getOrDefault(id, 0L));
            m.put("last_checked_in_at", Dates.plain(ts(lastAt.get(id))));
            Map<String, Object> ms = memberships.get(id);
            m.put("membership", ms == null ? null : membership(ms, today));
            Map<String, Object> t = tickets.get(id);
            m.put("pt_ticket", t == null ? null : ticket(t, trainerById, payByTicket));
            m.put("user", user);
            items.add(m);
        }
        return Paginator.of(items, total, page, perPage, request.getRequestURL().toString());
    }

    private static String statusOf(Map<String, Object> r, LocalDate today) {
        if (!flag(r.get("alive"))) {
            return "EXPIRED";
        }
        if (!flag(r.get("ends_after"))) {
            return "EXPIRING";
        }
        Object last = r.get("last_in") != null ? r.get("last_in") : r.get("joined_on");
        LocalDate lastDay = last instanceof java.sql.Date d ? d.toLocalDate() : LocalDate.parse(last.toString().substring(0, 10));
        return !lastDay.isAfter(today.minusDays(14)) ? "DORMANT" : "ACTIVE";
    }

    private static boolean flag(Object v) {
        return v instanceof Boolean b ? b : ((Number) v).intValue() != 0;
    }

    private static Map<String, Object> membership(Map<String, Object> r, LocalDate today) {
        LocalDate started = ((java.sql.Date) r.get("started_on")).toLocalDate();
        LocalDate ended = ((java.sql.Date) r.get("ended_on")).toLocalDate();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", ((Number) r.get("id")).longValue());
        m.put("center_user_id", ((Number) r.get("center_user_id")).longValue());
        m.put("name", r.get("name"));
        m.put("months", ((Number) r.get("months")).intValue());
        m.put("price", ((Number) r.get("price")).longValue());
        m.put("started_on", started.toString());
        m.put("ended_on", ended.toString());
        m.put("refunded_at", null);
        m.put("remaining_days", ChronoUnit.DAYS.between(today, ended));
        m.put("is_active", !started.isAfter(today) && !ended.isBefore(today) ? 1 : 0);
        return m;
    }

    private Map<String, Object> ticket(Map<String, Object> r, Map<Long, Map<String, Object>> trainerById, Map<Long, Map<String, Object>> payByTicket) {
        long id = ((Number) r.get("id")).longValue();
        int lessons = ((Number) r.get("lesson_count")).intValue();
        int used = ((Number) r.get("used_count")).intValue();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("center_user_id", ((Number) r.get("center_user_id")).longValue());
        m.put("trainer_id", ((Number) r.get("trainer_id")).longValue());
        m.put("name", r.get("name"));
        m.put("type", r.get("type"));
        m.put("lesson_count", lessons);
        m.put("lesson_minutes", ((Number) r.get("lesson_minutes")).intValue());
        m.put("price", ((Number) r.get("price")).longValue());
        m.put("started_on", ((java.sql.Date) r.get("started_on")).toLocalDate().toString());
        m.put("expired_on", ((java.sql.Date) r.get("expired_on")).toLocalDate().toString());
        m.put("refunded_at", null);
        m.put("used_count", used);
        m.put("remaining_count", lessons - used);
        m.put("trainer", trainerById.get(((Number) r.get("trainer_id")).longValue()));
        m.put("payment", payByTicket.get(id));
        return m;
    }

    @GetMapping("/api/owner/center-users/summary")
    Map<String, Object> summary(HttpServletRequest request) {
        long centerId = ownerCenter.currentOrFail(CurrentAccount.get().orElseThrow(), request.getHeader("X-Center-Id"));
        LocalDate today = LocalDate.now(Dates.SEOUL);
        Map<String, Object> bind = new HashMap<>();
        bind.put("c", centerId);
        bind.put("today", today);
        bind.put("expiring", today.plusDays(7));
        bind.put("dormant", today.minusDays(14));
        String alive = "select count(*) from center_users cu where cu.center_id = :c and cu.deleted_at is null";
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("total_count", jdbc.sql(alive).params(bind).query(Long.class).single());
        d.put("joined_this_month_count", jdbc.sql(alive + " and cu.joined_on between :first and :today").params(bind).param("first", today.withDayOfMonth(1)).query(Long.class).single());
        d.put("pt_active_count", jdbc.sql(alive + " and exists (select 1 from pt_tickets t where t.center_user_id = cu.id and t.deleted_at is null and t.refunded_at is null and t.started_on <= :today and t.expired_on >= :today and " + USED + " < t.lesson_count)").params(bind).query(Long.class).single());
        String ended = "t.type = 'NORMAL' and t.deleted_at is null and (t.refunded_at is not null or t.expired_on < :today or not (" + USED + " < t.lesson_count))";
        long endedCount = jdbc.sql(alive + " and exists (select 1 from pt_tickets t where t.center_user_id = cu.id and " + ended + ")").params(bind).query(Long.class).single();
        long reCount = jdbc.sql(alive + " and exists (select 1 from pt_tickets t where t.center_user_id = cu.id and " + ended + ") and (select count(*) from pt_tickets t where t.center_user_id = cu.id and t.type = 'NORMAL' and t.deleted_at is null) >= 2").params(bind).query(Long.class).single();
        d.put("re_registration_rate", endedCount == 0 ? null : (Object) Math.round((double) reCount / endedCount * 100));
        Map<String, Object> counts = new LinkedHashMap<>();
        for (String s : STATUSES) {
            counts.put(s, jdbc.sql("select count(*) from (" + BASE + ") x where " + statusWhere(s)).params(bind).query(Long.class).single());
        }
        d.put("status_counts", counts);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", d);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }

    private static Object ts(Object v) {
        return v instanceof java.sql.Timestamp t ? t.toLocalDateTime() : v;
    }
}
