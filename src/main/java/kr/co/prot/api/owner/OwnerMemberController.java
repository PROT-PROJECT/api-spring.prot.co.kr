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
import java.time.LocalDateTime;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.ModelNotFoundException;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\Owner\CenterUserController 의 summary, index (회원 관리 표) */
@RestController
public class OwnerMemberController {

    private static final List<String> STATUSES = List.of("ACTIVE", "EXPIRING", "EXPIRED", "DORMANT");
    private static final String DEDUCTED = "(select count(*) from lessons l where l.pt_ticket_id = t.id and (l.is_late_canceled = 1 or (l.status = 'COMPLETED' and (l.member_confirm_status is null or l.member_confirm_status in ('CONFIRMED', 'AUTO_CONFIRMED')))))";
    private static final String USED = "(select count(*) from lessons l where l.pt_ticket_id = t.id and (l.status != 'CANCELED' or l.is_late_canceled = 1))";

    private final JdbcClient jdbc;
    private final OwnerCenter ownerCenter;
    private final OwnerMemberView members;
    private final OwnerPaymentView payments;
    private final TrainerSummaries trainers;

    private final TransactionTemplate tx;

    public OwnerMemberController(TransactionTemplate tx, JdbcClient jdbc, OwnerCenter ownerCenter, OwnerMemberView members, OwnerPaymentView payments, TrainerSummaries trainers) {
        this.tx = tx;
        this.jdbc = jdbc;
        this.ownerCenter = ownerCenter;
        this.members = members;
        this.payments = payments;
        this.trainers = trainers;
    }

    // 상태 계산에 쓰는 값을 붙인 회원 목록 (CenterUser::scopeWithAliveValues, withUserStatusValues)
    private static final String SELECT = """
            select cu.*,
              (exists (select 1 from memberships m where m.center_user_id = cu.id and m.deleted_at is null and m.refunded_at is null and m.started_on <= :today and m.ended_on >= :today)
               or exists (select 1 from pt_tickets t where t.center_user_id = cu.id and t.deleted_at is null and t.refunded_at is null and t.started_on <= :today and t.expired_on >= :today and %1$s < t.lesson_count)) as alive,
              (exists (select 1 from memberships m where m.center_user_id = cu.id and m.deleted_at is null and m.refunded_at is null and m.ended_on > :expiring)
               or exists (select 1 from pt_tickets t where t.center_user_id = cu.id and t.deleted_at is null and t.refunded_at is null and t.expired_on > :expiring and %1$s < t.lesson_count)) as ends_after,
              coalesce(greatest((select max(ci.checked_in_on) from check_ins ci where ci.center_user_id = cu.id), cu.last_visited_on),
                       (select max(ci.checked_in_on) from check_ins ci where ci.center_user_id = cu.id), cu.last_visited_on) as last_in
            """.formatted(USED);
    private static final String BASE = SELECT + "from center_users cu where cu.center_id = :c and cu.deleted_at is null";

    private static String statusWhere(String status) {
        String visited = "coalesce(x.last_in, x.joined_on) <= :dormant";
        return switch (status) {
            case "EXPIRED" -> "x.alive = 0";
            case "EXPIRING" -> "x.alive = 1 and x.ends_after = 0";
            case "DORMANT" -> "x.alive = 1 and x.ends_after = 1 and " + visited;
            default -> "x.alive = 1 and x.ends_after = 1 and not (" + visited + ")";
        };
    }

    private static final List<String> SORTS = List.of("recent", "oldest", "name", "expiring");

    /** 목록 정렬 (alias 는 회원 행의 별칭). expiring 은 회원권이 가장 늦게 끝나는 날이 가까운 순이고 이미 끝났거나 회원권이 없는 회원은 뒤로 보낸다 */
    private static String orderBy(String sort, String alias) {
        String end = "(select max(m.ended_on) from memberships m where m.center_user_id = " + alias + ".id and m.deleted_at is null and m.refunded_at is null)";
        return switch (sort) {
            case "oldest" -> alias + ".joined_on, " + alias + ".id";
            case "name" -> alias + ".name, " + alias + ".id";
            case "expiring" -> "(" + end + " is null or " + end + " < :today), " + end + ", " + alias + ".id";
            default -> alias + ".joined_on desc, " + alias + ".id desc";
        };
    }

    @GetMapping("/api/owner/center-users")
    Map<String, Object> index(@RequestParam Map<String, String> params, HttpServletRequest request) {
        Rules rules = new Rules(params, Map.of("per_page", "페이지 크기", "status", "상태", "word", "검색어", "sort", "정렬"))
                .in("status", STATUSES).in("sort", SORTS).string("word", 50).integerBetween("page", 1, Integer.MAX_VALUE).integerBetween("per_page", 1, Integer.MAX_VALUE);
        rules.validate();
        long centerId = ownerCenter.currentOrFail(CurrentAccount.get().orElseThrow(), request.getHeader("X-Center-Id"));
        LocalDate today = LocalDate.now(Dates.SEOUL);
        Map<String, Object> bind = new HashMap<>();
        bind.put("c", centerId);
        bind.put("today", today);
        bind.put("expiring", today.plusDays(7));
        bind.put("dormant", today.minusDays(14));
        String word = rules.filled("word") ? " and cu.name like :word" : "";
        if (rules.filled("word")) {
            bind.put("word", "%" + rules.get("word") + "%");
        }
        int perPage = rules.filled("per_page") ? Integer.parseInt(rules.get("per_page")) : 10;
        int page = Paginator.pageOf(params.get("page"));
        String sort = rules.filled("sort") ? rules.get("sort") : "recent";
        long total;
        List<Map<String, Object>> rows;
        if (rules.filled("status")) {
            String where = " where " + statusWhere(rules.get("status"));
            total = jdbc.sql("select count(*) from (" + BASE + word + ") x" + where).params(bind).query(Long.class).single();
            rows = jdbc.sql("select x.* from (" + BASE + word + ") x" + where + " order by " + orderBy(sort, "x") + " limit :limit offset :offset")
                    .params(bind).param("limit", perPage).param("offset", (long) (page - 1) * perPage).query().listOfRows();
        } else {
            // 상태로 거르지 않으면 먼저 한 쪽만 잘라 낸 뒤 그 행에만 상태 값을 계산한다 (회원이 많아도 느려지지 않게)
            total = jdbc.sql("select count(*) from center_users cu where cu.center_id = :c and cu.deleted_at is null" + word).params(bind).query(Long.class).single();
            rows = jdbc.sql(SELECT + "from (select * from center_users cu where cu.center_id = :c and cu.deleted_at is null" + word
                            + " order by " + orderBy(sort, "cu") + " limit :limit offset :offset) cu order by " + orderBy(sort, "cu"))
                    .params(bind).param("limit", perPage).param("offset", (long) (page - 1) * perPage).query().listOfRows();
        }
        List<Map<String, Object>> items = boardItems(rows, today);
        return Paginator.of(items, total, page, perPage, request.getRequestURL().toString(), Paginator.keepQuery(request.getRequestURL().toString(), params));
    }

    /** 대표 회원 표의 한 행 (CenterUser::withBoardValues + CenterUserResource). 등록, 수정 응답이 쓴다 */
    Map<String, Object> boardRow(long centerId, long id, LocalDate today) {
        Map<String, Object> bind = new HashMap<>();
        bind.put("c", centerId);
        bind.put("today", today);
        bind.put("expiring", today.plusDays(7));
        bind.put("dormant", today.minusDays(14));
        bind.put("cid", id);
        List<Map<String, Object>> rows = jdbc.sql(BASE + " and cu.id = :cid").params(bind).query().listOfRows();
        return boardItems(rows, today).get(0);
    }

    private List<Map<String, Object>> boardItems(List<Map<String, Object>> rows, LocalDate today) {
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
            List<Map<String, Object>> ticketRows = jdbc.sql("select t.*, " + DEDUCTED + " as used_count from pt_tickets t where t.center_user_id in (:ids) and t.deleted_at is null and t.refunded_at is null and t.started_on <= :today and t.expired_on >= :today and " + USED + " < t.lesson_count order by t.expired_on desc, t.id desc")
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
        return items;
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
        m.put("bundle_id", r.get("bundle_id") == null ? null : ((Number) r.get("bundle_id")).longValue());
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
        StringBuilder sums = new StringBuilder();
        for (String s : STATUSES) {
            sums.append(sums.isEmpty() ? "" : ", ").append("coalesce(sum(").append(statusWhere(s)).append("), 0) as ").append(s);
        }
        Map<String, Object> row = jdbc.sql("select " + sums + " from (" + BASE + ") x").params(bind).query().singleRow();
        for (String s : STATUSES) {
            counts.put(s, ((Number) row.get(s)).longValue());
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

    /** PHP Owner\\CenterUserController::destroy — 회원 명부에서 지운다 (soft delete). 예정된 수업이 있으면 막는다 */
    @DeleteMapping("/api/owner/center-users/{id}")
    Map<String, Object> destroy(@PathVariable("id") String idText, HttpServletRequest request) {
        List<Map<String, Object>> found = idText.matches("\\d{1,18}")
                ? jdbc.sql("select id, center_id from center_users where id = :id and deleted_at is null").param("id", Long.parseLong(idText)).query().listOfRows() : List.of();
        if (found.isEmpty()) {
            throw new ModelNotFoundException("App\\Models\\CenterUser", idText);
        }
        long centerId = ownerCenter.currentOrFail(CurrentAccount.get().orElseThrow(), request.getHeader("X-Center-Id"));
        long id = ((Number) found.get(0).get("id")).longValue();
        if (((Number) found.get(0).get("center_id")).longValue() != centerId) {
            throw new FailedException("자기 센터 회원만 관리할 수 있습니다.");
        }
        String rejected = tx.execute(st -> {
            if (jdbc.sql("select id from center_users where id = :id and deleted_at is null for update").param("id", id).query().listOfRows().isEmpty()) {
                return null;
            }
            if (jdbc.sql("select count(*) from lessons where center_user_id = :id and status in ('SCHEDULED', 'IN_PROGRESS')").param("id", id).query(Long.class).single() > 0) {
                return "예정된 수업이 있는 회원은 삭제할 수 없습니다.";
            }
            LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
            jdbc.sql("update center_users set deleted_at = :now, updated_at = :now where id = :id").param("now", now).param("id", id).update();
            return null;
        });
        if (rejected != null) {
            throw new FailedException(rejected);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", true);
        out.put("data", null);
        out.put("message", "성공적으로 처리되었습니다.");
        return out;
    }
}
