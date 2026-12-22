package kr.co.prot.api.owner;

import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import kr.co.prot.api.auth.Account;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.booking.AvailabilityController;
import kr.co.prot.api.center.CenterService;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.Paginator;
import kr.co.prot.api.common.Rules;
import kr.co.prot.api.lesson.LessonController;
import kr.co.prot.api.trainer.TrainerSummaries;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\Owner\DashboardController — KPI 카드, 트레이너 일일 PT 시간표, 방금 작성된 수업 일지 */
@RestController
public class OwnerDashboardController {

    private static final DateTimeFormatter HM = DateTimeFormatter.ofPattern("HH:mm");

    private final JdbcClient jdbc;
    private final OwnerCenter ownerCenter;
    private final CenterService centers;
    private final TrainerSummaries trainers;
    private final LessonController lessons;

    public OwnerDashboardController(JdbcClient jdbc, OwnerCenter ownerCenter, CenterService centers, TrainerSummaries trainers, LessonController lessons) {
        this.jdbc = jdbc;
        this.ownerCenter = ownerCenter;
        this.centers = centers;
        this.trainers = trainers;
        this.lessons = lessons;
    }

    @GetMapping("/api/owner/dashboard")
    Map<String, Object> index(@RequestParam Map<String, String> params, HttpServletRequest request) {
        Rules rules = new Rules(params, Map.of("started_at", "시작일", "ended_at", "종료일"))
                .date("started_at").requiredWith("started_at", "ended_at")
                .date("ended_at").requiredWith("ended_at", "started_at").afterOrEqual("ended_at", "started_at");
        rules.validate();
        Account owner = CurrentAccount.get().orElseThrow();
        long centerId = ownerCenter.currentOrFail(owner, request.getHeader("X-Center-Id"));
        LocalDate today = LocalDate.now(Dates.SEOUL);
        LocalDate started = rules.filled("started_at") ? day(rules.get("started_at")) : today.withDayOfMonth(1);
        LocalDate ended = rules.filled("ended_at") ? day(rules.get("ended_at")) : today;
        LocalDate prevStarted = started.minusMonths(1);
        LocalDate prevEnded = ended.minusMonths(1);
        LocalDateTime endedAt = ended.atTime(23, 59, 59);
        LocalDateTime prevEndedAt = prevEnded.atTime(23, 59, 59);

        long appUsers = linkedAt(centerId, endedAt);
        long tickets = ticketsCreated(centerId, started, ended);
        long checkIns = checkInsOn(centerId, ended);
        long pending = pendingInquiries(centerId, endedAt);
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("started_at", started.toString());
        d.put("ended_at", ended.toString());
        d.put("app_user_count", appUsers);
        d.put("app_user_change", appUsers - linkedAt(centerId, prevEndedAt));
        d.put("pt_ticket_count", tickets);
        d.put("pt_ticket_change_rate", changeRate(tickets, ticketsCreated(centerId, prevStarted, prevEnded)));
        d.put("check_in_count", checkIns);
        d.put("check_in_change_rate", changeRate(checkIns, checkInsOn(centerId, prevEnded)));
        d.put("pending_inquiry_count", pending);
        d.put("pending_inquiry_change", pending - pendingInquiries(centerId, prevEndedAt));
        return ok(d);
    }

    private static LocalDate day(String v) {
        return LocalDate.parse(v.substring(0, 10).replaceAll("-(\\d)(?=-|$)", "-0$1"));
    }

    // CenterUser::countLinkedAt
    private long linkedAt(long centerId, LocalDateTime at) {
        return jdbc.sql("""
                select count(*) from center_users cu join users u on u.id = cu.user_id
                where cu.center_id = :c and cu.user_id is not null and cu.linked_at <= :at and (cu.deleted_at is null or cu.deleted_at > :at)
                  and (u.deleted_at is null or u.deleted_at > :at)""").param("c", centerId).param("at", at).query(Long.class).single();
    }

    private long ticketsCreated(long centerId, LocalDate from, LocalDate to) {
        return jdbc.sql("select count(*) from pt_tickets where center_id = :c and deleted_at is null and created_at >= :f and created_at <= :t")
                .param("c", centerId).param("f", from.atStartOfDay()).param("t", to.atTime(23, 59, 59)).query(Long.class).single();
    }

    private long checkInsOn(long centerId, LocalDate date) {
        return jdbc.sql("select count(*) from check_ins where center_id = :c and checked_in_on = :d").param("c", centerId).param("d", date).query(Long.class).single();
    }

    private long pendingInquiries(long centerId, LocalDateTime at) {
        return jdbc.sql("select count(*) from inquiries where center_id = :c and created_at <= :at and (answered_at is null or answered_at > :at)")
                .param("c", centerId).param("at", at).query(Long.class).single();
    }

    // MathUtils::getChangeRate
    private static Double changeRate(long current, long previous) {
        return previous == 0 ? null : Math.round((current - previous) / (double) previous * 1000) / 10.0;
    }

    @GetMapping("/api/owner/dashboard/trainer-timetable")
    Map<String, Object> timetable(HttpServletRequest request) {
        Account owner = CurrentAccount.get().orElseThrow();
        long centerId = ownerCenter.currentOrFail(owner, request.getHeader("X-Center-Id"));
        LocalDate today = LocalDate.now(Dates.SEOUL);
        List<Map<String, Object>> lessonRows = jdbc.sql("select l.*, t.name as t_name from lessons l join trainers t on t.id = l.trainer_id where l.center_id = :c and l.status != 'CANCELED' and l.scheduled_started_at >= :f and l.scheduled_started_at <= :to order by l.scheduled_started_at, l.id")
                .param("c", centerId).param("f", today.atStartOfDay()).param("to", today.atTime(23, 59, 59)).query().listOfRows();
        String weekday = centers.weekdayOf(today).equals("HOLIDAY") ? today.getDayOfWeek().name().substring(0, 3) : centers.weekdayOf(today);
        List<Map<String, Object>> avail = new ArrayList<>();
        for (Map<String, Object> a : jdbc.sql("""
                select a.*, t.name as t_name from availabilities a join trainers t on t.id = a.trainer_id
                where a.center_id = :c and a.day = :day and a.started_on <= :today and a.ended_on >= :today
                  and a.trainer_id in (select ct.trainer_id from center_trainers ct join trainers x on x.id = ct.trainer_id and x.deleted_at is null and x.suspended_at is null where ct.center_id = :c and ct.status = 'ACTIVE')
                order by a.start_time, a.id""").param("c", centerId).param("day", weekday).param("today", today).query().listOfRows()) {
            if (AvailabilityController.occursOn(a, today)) {
                avail.add(a);
            }
        }
        Map<Long, Map<String, Object>> columns = new TreeMap<>();
        List<Long> order = new ArrayList<>();
        for (Map<String, Object> a : avail) {
            order.add(((Number) a.get("trainer_id")).longValue());
        }
        for (Map<String, Object> l : lessonRows) {
            order.add(((Number) l.get("trainer_id")).longValue());
        }
        for (Long trainerId : order.stream().distinct().toList()) {
            List<Map<String, Object>> work = new ArrayList<>();
            String name = null;
            for (Map<String, Object> a : avail) {
                if (((Number) a.get("trainer_id")).longValue() == trainerId) {
                    name = name == null ? (String) a.get("t_name") : name;
                    Map<String, Object> w = new LinkedHashMap<>();
                    w.put("start_time", a.get("start_time"));
                    w.put("end_time", a.get("end_time"));
                    work.add(w);
                }
            }
            List<Map<String, Object>> ls = new ArrayList<>();
            for (Map<String, Object> l : lessonRows) {
                if (((Number) l.get("trainer_id")).longValue() == trainerId) {
                    name = name == null ? (String) l.get("t_name") : name;
                    LocalDateTime s = (LocalDateTime) l.get("scheduled_started_at");
                    LocalDateTime e = (LocalDateTime) l.get("scheduled_ended_at");
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", ((Number) l.get("id")).longValue());
                    m.put("start_time", s.format(HM));
                    m.put("end_time", e.toLocalDate().equals(today) ? e.format(HM) : "24:00");
                    m.put("is_completed", "COMPLETED".equals(l.get("status")) ? 1 : 0);
                    ls.add(m);
                }
            }
            Map<String, Object> col = new LinkedHashMap<>();
            col.put("trainer_id", trainerId);
            col.put("name", name);
            col.put("work_hours", work);
            col.put("lessons", ls);
            columns.put(trainerId, col);
        }
        List<Map<String, Object>> sorted = new ArrayList<>(columns.values());
        sorted.sort(Comparator.<Map<String, Object>, String>comparing(OwnerDashboardController::firstStart).thenComparing(c -> (Long) c.get("trainer_id")));
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("trainer_count", jdbc.sql("select count(*) from center_trainers where center_id = :c").param("c", centerId).query(Long.class).single());
        d.put("lesson_count", (long) lessonRows.size());
        d.put("completed_count", lessonRows.stream().filter(l -> "COMPLETED".equals(l.get("status"))).count());
        d.put("trainers", sorted);
        return ok(d);
    }

    @SuppressWarnings("unchecked")
    private static String firstStart(Map<String, Object> col) {
        String min = null;
        for (Map<String, Object> w : (List<Map<String, Object>>) col.get("work_hours")) {
            String t = (String) w.get("start_time");
            min = min == null || t.compareTo(min) < 0 ? t : min;
        }
        for (Map<String, Object> w : (List<Map<String, Object>>) col.get("lessons")) {
            String t = (String) w.get("start_time");
            min = min == null || t.compareTo(min) < 0 ? t : min;
        }
        return min == null ? "" : min;
    }

    @GetMapping("/api/owner/dashboard/lesson-journals")
    @SuppressWarnings("unchecked")
    Map<String, Object> journals(@RequestParam Map<String, String> params, HttpServletRequest request) {
        Rules rules = new Rules(params, Map.of("per_page", "페이지 크기")).integerBetween("page", 1, Integer.MAX_VALUE).integerBetween("per_page", 1, Integer.MAX_VALUE);
        rules.validate();
        Account owner = CurrentAccount.get().orElseThrow();
        long centerId = ownerCenter.currentOrFail(owner, request.getHeader("X-Center-Id"));
        int perPage = rules.filled("per_page") ? Integer.parseInt(rules.get("per_page")) : 10;
        int page = Paginator.pageOf(params.get("page"));
        String where = " from lesson_journals j join lessons l on l.id = j.lesson_id where j.written_at is not null and l.center_id = :c";
        long total = jdbc.sql("select count(*)" + where).param("c", centerId).query(Long.class).single();
        List<Map<String, Object>> rows = jdbc.sql("select j.*" + where + " order by j.written_at desc, j.id desc limit :limit offset :offset")
                .param("c", centerId).param("limit", perPage).param("offset", (long) (page - 1) * perPage).query().listOfRows();
        List<Long> ids = rows.stream().map(r -> ((Number) r.get("id")).longValue()).toList();
        Map<Long, List<Map<String, Object>>> exercises = lessons.exercises(ids, true);
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> j : rows) {
            long id = ((Number) j.get("id")).longValue();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("lesson_id", ((Number) j.get("lesson_id")).longValue());
            m.put("routine_id", j.get("routine_id") == null ? null : ((Number) j.get("routine_id")).longValue());
            m.put("body_part", j.get("body_part"));
            m.put("review", j.get("review"));
            m.put("link_url", j.get("link_url"));
            m.put("saved_at", Dates.plain(j.get("saved_at")));
            m.put("written_at", Dates.plain(j.get("written_at")));
            m.put("created_at", Dates.isoUtc(Dates.plain(ts(j.get("created_at")))));
            m.put("updated_at", Dates.isoUtc(Dates.plain(ts(j.get("updated_at")))));
            m.put("exercises", exercises.getOrDefault(id, List.of()));
            m.put("lesson", lesson(((Number) j.get("lesson_id")).longValue()));
            items.add(m);
        }
        return Paginator.of(items, total, page, perPage, request.getRequestURL().toString());
    }

    // LessonResource (대표 경로): 메모, 만족도 없음. 트레이너는 연락처가 보인다
    private Map<String, Object> lesson(long lessonId) {
        Map<String, Object> r = jdbc.sql("select * from lessons where id = :id").param("id", lessonId).query().listOfRows().get(0);
        LocalDateTime now = LocalDateTime.now(Dates.SEOUL);
        LocalDateTime startedAt = (LocalDateTime) r.get("started_at");
        LocalDateTime endedAt = (LocalDateTime) r.get("ended_at");
        LocalDateTime pausedAt = (LocalDateTime) r.get("paused_at");
        Map<String, Object> m = new LinkedHashMap<>(kr.co.prot.api.trainerapp.TrainerLessonView.of(r));
        m.remove("memo");
        long trainerId = ((Number) r.get("trainer_id")).longValue();
        m.put("center_user", lessons.centerUser(((Number) r.get("center_user_id")).longValue()));
        Map<String, Object> t = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : trainers.byIds(List.of(trainerId)).get(trainerId).entrySet()) {
            t.put(e.getKey(), e.getValue());
            if ("name".equals(e.getKey())) {
                t.put("contact", jdbc.sql("select contact from trainers where id = :id").param("id", trainerId).query(String.class).single());
            }
        }
        m.put("trainer", t);
        return m;
    }

    private static Object ts(Object v) {
        return v instanceof java.sql.Timestamp t ? t.toLocalDateTime() : v;
    }

    private static Map<String, Object> ok(Object data) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", data);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }
}
