package kr.co.prot.api.trainerapp;

import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.auth.Account;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.ModelNotFoundException;
import kr.co.prot.api.common.Paginator;
import kr.co.prot.api.common.Rules;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\Trainer\TrainerUserController::index, show — 내 담당 회원 목록과 상세 (코칭 메모 수정은 PHP) */
@RestController
public class TrainerUserController {

    private static final List<String> STATUSES = List.of("ACTIVE", "EXPIRING", "EXPIRED", "NEW");
    public static final List<String> SORTS = List.of("recent", "name", "schedule", "expiring");
    private static final String NOT_MANAGED = "담당 회원이 아닙니다.";

    // 한 담당 회원 행과 상태 계산값 (CenterUser::withAliveValues, TrainerUser::withActivityValues)
    private static final String SELECT = """
            select tu.*, cu.name as cu_name,
              exists (select 1 from memberships m where m.center_user_id = cu.id and m.deleted_at is null and m.refunded_at is null and m.started_on <= :today and m.ended_on >= :today)
                or exists (select 1 from pt_tickets t where t.center_user_id = cu.id and t.deleted_at is null and t.refunded_at is null and t.started_on <= :today and t.expired_on >= :today
                  and (select count(*) from lessons l where l.pt_ticket_id = t.id and (l.status != 'CANCELED' or l.is_late_canceled = 1)) < t.lesson_count) as is_alive,
              exists (select 1 from memberships m where m.center_user_id = cu.id and m.deleted_at is null and m.refunded_at is null and m.ended_on > :expiring)
                or exists (select 1 from pt_tickets t where t.center_user_id = cu.id and t.deleted_at is null and t.refunded_at is null and t.expired_on > :expiring
                  and (select count(*) from lessons l where l.pt_ticket_id = t.id and (l.status != 'CANCELED' or l.is_late_canceled = 1)) < t.lesson_count) as ends_after,
              (select min(m.ended_on) from memberships m where m.center_user_id = cu.id and m.deleted_at is null and m.refunded_at is null and m.ended_on >= :today) as next_end_on,
              (select max(l.scheduled_started_at) from lessons l where l.trainer_id = tu.trainer_id and l.center_user_id = tu.center_user_id and l.status != 'CANCELED' and l.scheduled_started_at <= :endOfToday) as last_activity_at,
              (select count(*) from lessons l where l.trainer_id = tu.trainer_id and l.center_user_id = tu.center_user_id and l.status = 'COMPLETED') as completed_count,
              (select min(l.scheduled_started_at) from lessons l where l.trainer_id = tu.trainer_id and l.center_user_id = tu.center_user_id and l.status in ('SCHEDULED', 'IN_PROGRESS')
                and (l.status = 'IN_PROGRESS' or l.scheduled_ended_at > :now)) as next_lesson_at
            from trainer_users tu join center_users cu on cu.id = tu.center_user_id
            where tu.trainer_id = :t""";

    private final JdbcClient jdbc;
    private final TrainerCenter trainerCenter;

    public TrainerUserController(JdbcClient jdbc, TrainerCenter trainerCenter) {
        this.jdbc = jdbc;
        this.trainerCenter = trainerCenter;
    }

    @GetMapping("/api/trainer/users")
    Map<String, Object> index(@RequestParam Map<String, String> params, HttpServletRequest request) {
        Rules rules = new Rules(params, Map.of("per_page", "페이지 크기", "word", "검색어", "status", "상태", "sort", "정렬")).in("status", STATUSES).in("sort", SORTS).string("word", 50)
                .integerBetween("page", 1, Integer.MAX_VALUE).integerBetween("per_page", 1, Integer.MAX_VALUE);
        rules.validate();
        Account trainer = CurrentAccount.get().orElseThrow();
        long centerId = trainerCenter.currentOrFail(trainer, request.getHeader("X-Center-Id"));
        return list(rules, params, request, trainer.id(), centerId);
    }

    /** 트레이너앱 회원 목록과 대표 웹 트레이너의 회원 리스트가 같이 쓰는 조회 (ApiController::getTrainerUserList) */
    public Map<String, Object> list(Rules rules, Map<String, String> params, HttpServletRequest request, long trainerId, long centerId) {
        List<Map<String, Object>> all = rows(trainerId, centerId, null);

        Map<String, Object> counts = new LinkedHashMap<>();
        for (String s : STATUSES) {
            counts.put(s, all.stream().filter(r -> s.equals(statusOf(r))).count());
        }
        String word = rules.filled("word") ? rules.get("word").toLowerCase() : null;
        List<Map<String, Object>> list = all.stream()
                .filter(r -> word == null || ((String) r.get("cu_name")).toLowerCase().contains(word))
                .filter(r -> !rules.filled("status") || rules.get("status").equals(statusOf(r)))
                .sorted("name".equals(params.get("sort"))
                        ? Comparator.comparing((Map<String, Object> r) -> (String) r.get("cu_name"), String.CASE_INSENSITIVE_ORDER).thenComparing(r -> -((Number) r.get("id")).longValue())
                        : "expiring".equals(params.get("sort"))
                        ? Comparator.comparing((Map<String, Object> r) -> r.get("next_end_on") == null).thenComparing(r -> (java.sql.Date) r.get("next_end_on"), Comparator.nullsFirst(Comparator.<java.sql.Date>naturalOrder()))
                                .thenComparing(r -> (String) r.get("cu_name"), String.CASE_INSENSITIVE_ORDER).thenComparing(r -> -((Number) r.get("id")).longValue())
                        : "schedule".equals(params.get("sort"))
                        ? Comparator.comparing((Map<String, Object> r) -> r.get("next_lesson_at") == null).thenComparing(r -> (LocalDateTime) r.get("next_lesson_at"), Comparator.nullsFirst(Comparator.<LocalDateTime>naturalOrder()))
                                .thenComparing(r -> (String) r.get("cu_name"), String.CASE_INSENSITIVE_ORDER).thenComparing(r -> -((Number) r.get("id")).longValue())
                        : Comparator.comparing((Map<String, Object> r) -> (LocalDateTime) r.get("last_activity_at"), Comparator.nullsFirst(Comparator.<LocalDateTime>naturalOrder())).reversed().thenComparing(r -> -((Number) r.get("id")).longValue()))
                .toList();
        int perPage = rules.filled("per_page") ? Integer.parseInt(rules.get("per_page")) : 10;
        int page = Paginator.pageOf(params.get("page"));
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : list.stream().skip((long) (page - 1) * perPage).limit(perPage).toList()) {
            items.add(resource(r, false, null));
        }
        Map<String, Object> body = Paginator.of(items, list.size(), page, perPage, request.getRequestURL().toString(), Paginator.keepQuery(request.getRequestURL().toString(), params));
        body.put("total_count", (long) all.size());
        body.put("status_counts", counts);
        return body;
    }

    /** 이 트레이너의 담당 회원 한 행 (오늘의 PT 없이). 담당이 아니면 null */
    public Map<String, Object> detail(long trainerId, long centerId, long centerUserId) {
        List<Map<String, Object>> found = rows(trainerId, centerId, centerUserId);
        return found.isEmpty() ? null : resource(found.get(0), false, null);
    }

    @GetMapping("/api/trainer/users/{id}")
    Map<String, Object> show(@PathVariable String id, HttpServletRequest request) {
        long centerUserId = id.matches("\\d{1,18}") ? Long.parseLong(id) : -1;
        boolean exists = jdbc.sql("select count(*) from center_users where id = :id and deleted_at is null").param("id", centerUserId).query(Long.class).single() > 0;
        if (!exists) {
            throw new ModelNotFoundException("App\\Models\\CenterUser", id);
        }
        Account trainer = CurrentAccount.get().orElseThrow();
        long centerId = trainerCenter.currentOrFail(trainer, request.getHeader("X-Center-Id"));
        List<Map<String, Object>> found = rows(trainer.id(), centerId, centerUserId);
        if (found.isEmpty()) {
            throw new FailedException(NOT_MANAGED);
        }
        Map<String, Object> row = found.get(0);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        Map<String, Object> data = resource(row, true, todayLesson(trainer.id(), centerUserId));
        data.put("can_message", AssignedTrainers.canEnter(jdbc, trainer.id(), centerUserId) ? 1 : 0);
        body.put("data", data);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }

    /** PHP Trainer\\TrainerUserController::updateCoachingMemo — 비워 보내면 지우고, 수정 시각을 남긴다 */
    @PatchMapping("/api/trainer/users/{id}/coaching-memo")
    Map<String, Object> updateCoachingMemo(@PathVariable String id, @RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        Rules rules = Rules.ofBody(body, Map.of());
        if (body != null && body.get("coaching_memo") != null && !(body.get("coaching_memo") instanceof String)) {
            rules.addError("coaching_memo", "coaching memo", ":attribute(은)는 문자열이어야 합니다.");
        } else {
            rules.string("coaching_memo", 1000);
        }
        rules.validate();
        long centerUserId = id.matches("\\d{1,18}") ? Long.parseLong(id) : -1;
        boolean exists = jdbc.sql("select count(*) from center_users where id = :id and deleted_at is null").param("id", centerUserId).query(Long.class).single() > 0;
        if (!exists) {
            throw new ModelNotFoundException("App\\Models\\CenterUser", id);
        }
        Account trainer = CurrentAccount.get().orElseThrow();
        long centerId = trainerCenter.currentOrFail(trainer, request.getHeader("X-Center-Id"));
        if (rows(trainer.id(), centerId, centerUserId).isEmpty()) {
            throw new FailedException(NOT_MANAGED);
        }
        if (!isOngoing(((Number) rows(trainer.id(), centerId, centerUserId).get(0).get("id")).longValue())) {
            throw new FailedException("담당이 끝난 회원의 메모는 고칠 수 없습니다.");
        }
        LocalDateTime now = LocalDateTime.now(Dates.SEOUL);
        jdbc.sql("update trainer_users set coaching_memo = :m, memo_updated_at = :now, updated_at = :now where trainer_id = :t and center_user_id = :cu")
                .param("m", rules.get("coaching_memo"), java.sql.Types.VARCHAR).param("now", now).param("t", trainer.id()).param("cu", centerUserId).update();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", true);
        out.put("data", resource(rows(trainer.id(), centerId, centerUserId).get(0), false, null));
        out.put("message", "성공적으로 처리되었습니다.");
        return out;
    }

    private List<Map<String, Object>> rows(long trainerId, long centerId, Long centerUserId) {
        LocalDate today = LocalDate.now(Dates.SEOUL);
        return jdbc.sql(SELECT + " and cu.center_id = :c and cu.deleted_at is null" + (centerUserId == null ? "" : " and tu.center_user_id = :cu"))
                .param("today", today).param("expiring", today.plusDays(7)).param("endOfToday", today.atTime(23, 59, 59)).param("now", LocalDateTime.now(Dates.SEOUL).withNano(0)).param("t", trainerId).param("c", centerId)
                .params(centerUserId == null ? Map.of() : Map.of("cu", centerUserId)).query().listOfRows();
    }

    /** CenterUser::getTrainerUserStatus — 이 트레이너와 이어진 행이 있으면 그 기준, 없으면 이용 중인지 만료 임박인지만 본다 */
    public String statusFor(long trainerId, long centerUserId) {
        LocalDate today = LocalDate.now(Dates.SEOUL);
        List<Map<String, Object>> found = jdbc.sql(SELECT + " and tu.center_user_id = :cu")
                .param("today", today).param("expiring", today.plusDays(7)).param("endOfToday", today.atTime(23, 59, 59)).param("now", LocalDateTime.now(Dates.SEOUL).withNano(0)).param("t", trainerId).param("cu", centerUserId).query().listOfRows();
        if (!found.isEmpty()) {
            return statusOf(found.get(0));
        }
        Map<String, Object> r = jdbc.sql("select " + SELECT.substring(SELECT.indexOf("exists (select 1 from memberships m"), SELECT.indexOf("(select max(")).replace("cu.id", ":cu").replace(" as ends_after,", " as ends_after")
                .replace("tu.trainer_id", ":t"))
                .param("today", today).param("expiring", today.plusDays(7)).param("cu", centerUserId).query().listOfRows().get(0);
        return !flag(r.get("is_alive")) ? "EXPIRED" : flag(r.get("ends_after")) ? "ACTIVE" : "EXPIRING";
    }

    private static boolean flag(Object v) {
        return v instanceof Boolean b ? b : ((Number) v).intValue() != 0;
    }

    // TrainerUser::getUserStatus (트레이너 기준: 휴면 없음)
    private static String statusOf(Map<String, Object> r) {
        if (!flag(r.get("is_alive"))) {
            return "EXPIRED";
        }
        if (!flag(r.get("ends_after"))) {
            return "EXPIRING";
        }
        LocalDateTime created = ((java.sql.Timestamp) r.get("created_at")).toLocalDateTime();
        boolean recent = !created.isBefore(LocalDate.now(Dates.SEOUL).minusDays(7).atStartOfDay());
        return recent && ((Number) r.get("completed_count")).longValue() == 0 ? "NEW" : "ACTIVE";
    }

    private boolean isOngoing(long trainerUserId) {
        return jdbc.sql("select count(*) from trainer_users tu where tu.id = :id and" + AssignedTrainers.ONGOING)
                .param("id", trainerUserId).param("today", LocalDate.now(Dates.SEOUL)).query(Long.class).single() > 0;
    }

    private Map<String, Object> resource(Map<String, Object> r, boolean detail, Map<String, Object> todayLesson) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", ((Number) r.get("id")).longValue());
        m.put("trainer_id", ((Number) r.get("trainer_id")).longValue());
        m.put("center_user_id", ((Number) r.get("center_user_id")).longValue());
        m.put("source", r.get("source"));
        // 담당이 끝난 회원의 메모는 트레이너에게 내려주지 않는다 (대표는 본다. 지우지 않아 담당이 다시 이어지면 트레이너에게도 보인다)
        boolean ongoing = CurrentAccount.get().orElseThrow().type() != kr.co.prot.api.auth.AccountType.TRAINER || isOngoing(((Number) r.get("id")).longValue());
        m.put("coaching_memo", ongoing ? r.get("coaching_memo") : null);
        m.put("is_memo_locked", ongoing ? 0 : 1);
        m.put("memo_updated_at", Dates.plain(r.get("memo_updated_at")));
        m.put("created_at", Dates.isoUtc(Dates.plain(r.get("created_at"))));
        m.put("status", statusOf(r));
        m.put("last_activity_at", Dates.plain(r.get("last_activity_at")));
        m.put("next_lesson_at", Dates.plain(r.get("next_lesson_at")));
        m.put("next_end_on", Dates.plain(r.get("next_end_on")));
        m.put("lesson_number", ((Number) r.get("completed_count")).longValue() + 1);
        if (detail) {
            m.put("today_lesson", todayLesson);
        }
        Map<String, Object> cu = new LinkedHashMap<>();
        cu.put("id", ((Number) r.get("center_user_id")).longValue());
        cu.put("name", r.get("cu_name"));
        m.put("center_user", cu);
        return m;
    }

    // TrainerUser::getTodayLesson — 오늘 진행 중 수업, 없으면 오늘 예약 시간이 끝나지 않은 가장 이른 예정 수업 (일지 포함)
    private Map<String, Object> todayLesson(long trainerId, long centerUserId) {
        LocalDate today = LocalDate.now(Dates.SEOUL);
        var base = "select * from lessons where trainer_id = :t and center_user_id = :cu and scheduled_started_at >= :f and scheduled_started_at <= :to ";
        Map<String, Object> row = jdbc.sql(base + "and status = 'IN_PROGRESS' limit 1").param("t", trainerId).param("cu", centerUserId)
                .param("f", today.atStartOfDay()).param("to", today.atTime(23, 59, 59)).query().listOfRows().stream().findFirst().orElse(null);
        if (row == null) {
            row = jdbc.sql(base + "and status = 'SCHEDULED' and scheduled_ended_at > :now order by scheduled_started_at, id limit 1").param("t", trainerId).param("cu", centerUserId)
                    .param("f", today.atStartOfDay()).param("to", today.atTime(23, 59, 59)).param("now", LocalDateTime.now(Dates.SEOUL)).query().listOfRows().stream().findFirst().orElse(null);
        }
        if (row == null) {
            return null;
        }
        Map<String, Object> m = TrainerLessonView.of(row);
        Map<String, Object> j = jdbc.sql("select * from lesson_journals where lesson_id = :id").param("id", ((Number) row.get("id")).longValue()).query().listOfRows().stream().findFirst().orElse(null);
        if (j == null) {
            m.put("journal", null);
        } else {
            Map<String, Object> jm = new LinkedHashMap<>();
            jm.put("id", ((Number) j.get("id")).longValue());
            jm.put("lesson_id", ((Number) j.get("lesson_id")).longValue());
            jm.put("routine_id", j.get("routine_id") == null ? null : ((Number) j.get("routine_id")).longValue());
            jm.put("body_part", j.get("body_part"));
            jm.put("review", j.get("review"));
            jm.put("link_url", j.get("link_url"));
            jm.put("saved_at", Dates.plain(j.get("saved_at")));
            jm.put("written_at", Dates.plain(j.get("written_at")));
            jm.put("created_at", Dates.isoUtc(Dates.plain(j.get("created_at"))));
            jm.put("updated_at", Dates.isoUtc(Dates.plain(j.get("updated_at"))));
            m.put("journal", jm);
        }
        return m;
    }
}
