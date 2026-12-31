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
import kr.co.prot.api.common.FailedException;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\\Admin\\LessonController 의 index, show (수정은 PHP) */
@RestController
public class AdminLessonController {

    private static final Map<String, String> ATTRS = Map.ofEntries(
            Map.entry("per_page", "페이지 크기"), Map.entry("status", "상태"), Map.entry("started_at", "시작일"), Map.entry("ended_at", "종료일"),
            Map.entry("order_by", "정렬 기준"), Map.entry("order_direction", "정렬 방향"));
    private static final String USED = "(select count(*) from lessons l where l.pt_ticket_id = p.id and (l.is_late_canceled = 1 or (l.status = 'COMPLETED' and (l.member_confirm_status is null or l.member_confirm_status in ('CONFIRMED', 'AUTO_CONFIRMED')))))";

    private final JdbcClient jdbc;
    private final AdminAccountController accounts;
    private final AdminMemberController members;

    private final TransactionTemplate tx;
    private final kr.co.prot.api.center.CenterService centerService;
    private final kr.co.prot.api.notification.Notifier notifier;
    private final AdminCenterController adminCenters;
    private final kr.co.prot.api.conversation.ConversationWriter conversations;

    public AdminLessonController(JdbcClient jdbc, AdminAccountController accounts, AdminMemberController members, TransactionTemplate tx, kr.co.prot.api.center.CenterService centerService, kr.co.prot.api.notification.Notifier notifier, AdminCenterController adminCenters,
            kr.co.prot.api.conversation.ConversationWriter conversations) {
        this.conversations = conversations;
        this.adminCenters = adminCenters;
        this.notifier = notifier;
        this.tx = tx;
        this.centerService = centerService;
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
            m.put("is_direct", r.get("pt_booking_id") == null ? 1 : 0);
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
            m.put("is_no_show", asInt(r.get("is_no_show")));
            m.put("member_confirm_status", r.get("member_confirm_status"));
            if (r.get("member_confirm_due_at") != null) {
                m.put("member_confirm_due_at", Dates.plain(r.get("member_confirm_due_at")));
            }
            m.put("restored_at", Dates.plain(r.get("restored_at")));
            m.put("restore_reason", r.get("restore_reason"));
            if (detail) {
                m.put("is_restorable", kr.co.prot.api.trainerapp.TrainerLessonView.restorable(jdbc, r) ? 1 : 0);
            }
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

    // ---- 수정 (PHP Admin\\LessonController::update) ----

    private static final java.util.Set<String> UNFINISHED = java.util.Set.of("SCHEDULED", "IN_PROGRESS");

    private static boolean uses(String status, int late) {
        return !"CANCELED".equals(status) || late == 1;
    }

    private static String str(LocalDateTime t) {
        return t == null ? null : t.format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
    }

    private long usedCount(long ticketId) {
        return jdbc.sql("select count(*) from lessons where pt_ticket_id = :t and (status != 'CANCELED' or is_late_canceled = 1)").param("t", ticketId).query(Long.class).single();
    }

    @SuppressWarnings("unchecked")
    @RequestMapping(value = "/api/admin/lessons/{id}", method = {RequestMethod.PUT, RequestMethod.PATCH})
    Map<String, Object> update(@PathVariable("id") String idText, @RequestBody(required = false) Map<String, Object> body) {
        List<Map<String, Object>> found = idText.matches("\\d{1,18}")
                ? jdbc.sql("select * from lessons where id = :id").param("id", Long.parseLong(idText)).query().listOfRows() : List.of();
        if (found.isEmpty()) {
            throw new ModelNotFoundException("App\\Models\\Lesson", idText);
        }
        Map<String, Object> in = body == null ? Map.of() : body;
        Rules r = Rules.ofBody(in, Map.of("status", "상태"));
        r.required("status").in("status", List.of("SCHEDULED", "IN_PROGRESS", "COMPLETED", "CANCELED"));
        r.bool("is_late_canceled");
        r.required("scheduled_started_at").date("scheduled_started_at");
        r.required("scheduled_ended_at").date("scheduled_ended_at");
        // after: 은 날짜를 읽지 못해도 실패로 따로 센다
        if (r.filled("scheduled_started_at") && r.filled("scheduled_ended_at")
                && (r.hasError("scheduled_started_at") || r.hasError("scheduled_ended_at") || !AdminTrainerController.verifiedAt(r.get("scheduled_ended_at")).isAfter(AdminTrainerController.verifiedAt(r.get("scheduled_started_at"))))) {
            r.addErrorAlso("scheduled_ended_at", r.name("scheduled_ended_at"), ":attribute(은)는 " + r.name("scheduled_started_at") + " 이후여야 합니다.");
        }
        r.validate();
        long lessonId = id(found.get(0).get("id"));
        java.util.concurrent.atomic.AtomicBoolean centerLoaded = new java.util.concurrent.atomic.AtomicBoolean();
        String rejected = tx.execute(st -> {
            Map<String, Object> first = found.get(0);
            jdbc.sql("select id from trainers where id = :id for update").param("id", id(first.get("trainer_id"))).query().listOfRows();
            Map<String, Object> booking = first.get("pt_booking_id") == null ? null
                    : jdbc.sql("select * from pt_bookings where id = :id for update").param("id", id(first.get("pt_booking_id"))).query().listOfRows().stream().findFirst().orElseThrow(() -> new ModelNotFoundException("App\\Models\\PtBooking", String.valueOf(first.get("pt_booking_id"))));
            // 완료로 바꾸면 수업 종료 카드가 대화를 연다. 수락과 같은 순서(트레이너, 신청, 명부 행, 이용권)로 잡는다
            jdbc.sql("select id from center_users where id = :id for update").param("id", id(first.get("center_user_id"))).query().listOfRows();
            long ticketId = id(first.get("pt_ticket_id"));
            Map<String, Object> ticket = jdbc.sql("select * from pt_tickets where id = :id for update").param("id", ticketId).query().listOfRows().get(0);
            Map<String, Object> lesson = jdbc.sql("select * from lessons where id = :id for update").param("id", lessonId).query().listOfRows().get(0);
            String oldStatus = (String) lesson.get("status");
            String newStatus = r.get("status");
            boolean canceledByUser = booking != null && "CANCELED".equals(booking.get("status"));
            if (canceledByUser && !newStatus.equals(oldStatus)) {
                return "회원이 취소한 수업은 상태를 바꿀 수 없습니다.";
            }
            int oldLate = asInt(lesson.get("is_late_canceled"));
            boolean requestLate = r.filled("is_late_canceled") && "1".equals(r.get("is_late_canceled"));
            int late = r.filled("is_late_canceled") ? (requestLate ? 1 : 0) : oldLate;
            if (!"CANCELED".equals(newStatus)) {
                if (requestLate) {
                    return "취소한 수업만 늦은 취소로 둘 수 있습니다.";
                }
                late = 0;
            }
            LocalDateTime oldStart = (LocalDateTime) lesson.get("started_at");
            long trainerId = id(lesson.get("trainer_id"));
            if ("IN_PROGRESS".equals(newStatus) && !"IN_PROGRESS".equals(oldStatus)) {
                if (oldStart == null) {
                    return "시작한 적 없는 수업은 진행 중으로 바꿀 수 없습니다.";
                }
                boolean other = jdbc.sql("select center_id from lessons where trainer_id = :t and status = 'IN_PROGRESS' and id != :id").param("t", trainerId).param("id", lessonId)
                        .query(Long.class).list().stream().anyMatch(centerService::isUsable);
                if (other) {
                    return "진행 중인 수업을 먼저 종료해주세요.";
                }
            }
            boolean wasActive = !"CANCELED".equals(oldStatus);
            boolean wasUnfinished = UNFINISHED.contains(oldStatus);
            boolean wasUsing = uses(oldStatus, oldLate);
            LocalDateTime newSchedStart = AdminTrainerController.verifiedAt(r.get("scheduled_started_at"));
            LocalDateTime newSchedEnd = AdminTrainerController.verifiedAt(r.get("scheduled_ended_at"));
            String newStartStr = str(newSchedStart);
            String newEndStr = str(newSchedEnd);
            boolean startChanged = !newStartStr.equals(str((LocalDateTime) lesson.get("scheduled_started_at")));
            boolean endChanged = !newEndStr.equals(str((LocalDateTime) lesson.get("scheduled_ended_at")));
            boolean timeTaken = !"CANCELED".equals(newStatus) && (!wasActive || startChanged || endChanged);
            if (timeTaken && jdbc.sql("select count(*) from lessons where trainer_id = :t and status != 'CANCELED' and id != :id and scheduled_started_at < :e and scheduled_ended_at > :s")
                    .param("t", trainerId).param("id", lessonId).param("e", newEndStr).param("s", newStartStr).query(Long.class).single() > 0) {
                return "같은 시간에 다른 수업이 있습니다.";
            }
            boolean unfinished = UNFINISHED.contains(newStatus);
            boolean reusing = !wasUsing && uses(newStatus, late);
            boolean entering = unfinished && (!wasUnfinished || timeTaken);
            boolean ticketTrashed = ticket.get("deleted_at") != null;
            if ((reusing || entering) && ticketTrashed) {
                return "삭제한 이용권입니다.";
            }
            long used = usedCount(ticketId);
            if (reusing || entering) {
                if (ticket.get("refunded_at") != null) {
                    return "환불한 이용권입니다.";
                }
                if (reusing && ((Number) ticket.get("lesson_count")).longValue() - used < 1) {
                    return "남은 횟수가 없습니다.";
                }
                if (unfinished) {
                    String day = newStartStr.substring(0, 10);
                    if (day.compareTo(String.valueOf(ticket.get("started_on"))) < 0 || day.compareTo(String.valueOf(ticket.get("expired_on"))) > 0) {
                        return "이용권 기간 밖의 날짜입니다.";
                    }
                }
            }
            long round = id(lesson.get("round"));
            if (reusing) {
                round = used + 1;
            }
            LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
            boolean reverted = !newStatus.equals(oldStatus) && "SCHEDULED".equals(newStatus);
            Object rescheduledAt = lesson.get("rescheduled_at");
            if (startChanged || reverted) {
                rescheduledAt = now;
            }
            Object endedAt = lesson.get("ended_at");
            Object startedAt = oldStart;
            Object pausedAt = lesson.get("paused_at");
            long pausedSeconds = id(lesson.get("paused_seconds"));
            if ("IN_PROGRESS".equals(newStatus)) {
                endedAt = null;
            } else if (pausedAt != null) {
                pausedSeconds += Math.max(0, Duration.between((LocalDateTime) pausedAt, now).getSeconds());
                pausedAt = null;
            }
            if ("COMPLETED".equals(newStatus) && !newStatus.equals(oldStatus)) {
                if (oldStart == null) {
                    startedAt = newSchedStart;
                    endedAt = newSchedEnd;
                } else if (endedAt == null) {
                    endedAt = now;
                }
            }
            // PHP Lesson::booted — 끝난 수업이 되면 회원에게 확인을 요청하고, 끝난 수업이 아니게 되면 요청을 지운다
            Object confirmStatus = lesson.get("member_confirm_status");
            Object confirmRequestedAt = lesson.get("member_confirm_requested_at");
            Object confirmDueAt = lesson.get("member_confirm_due_at");
            Object confirmResolvedAt = lesson.get("member_confirm_resolved_at");
            boolean notifyConfirm = false;
            if (!newStatus.equals(oldStatus)) {
                if (!"COMPLETED".equals(newStatus)) {
                    confirmStatus = null;
                    confirmRequestedAt = null;
                    confirmDueAt = null;
                    confirmResolvedAt = null;
                } else {
                    Long memberUserId = jdbc.sql("select user_id from center_users where id = :id").param("id", id(lesson.get("center_user_id"))).query(Long.class).optional().orElse(null);
                    if (memberUserId != null) {
                        Object confirmHours = jdbc.sql("select lesson_confirm_hours from centers where id = :id").param("id", id(lesson.get("center_id"))).query().singleValue();
                        notifyConfirm = !"PENDING".equals(confirmStatus);
                        confirmStatus = "PENDING";
                        confirmRequestedAt = now;
                        boolean journalSent = jdbc.sql("select count(*) from lesson_journals where lesson_id = :l and written_at is not null").param("l", lessonId).query(Long.class).single() > 0;
                        centerLoaded.set(journalSent);   // PHP 는 일지가 도착했을 때만 center 관계를 불러온다 (newConfirmDueAt)
                        confirmDueAt = journalSent ? now.plusHours(confirmHours == null ? 24 : ((Number) confirmHours).longValue()) : null;
                    }
                }
            }
            jdbc.sql("""
                    update lessons set updated_at = if(status <=> :st and is_late_canceled <=> :late and scheduled_started_at <=> :ss and scheduled_ended_at <=> :se and round <=> :round
                        and rescheduled_at <=> :resch and started_at <=> :sa and ended_at <=> :ea and paused_at <=> :pa and paused_seconds <=> :ps
                        and member_confirm_status <=> :cs and member_confirm_requested_at <=> :cra and member_confirm_due_at <=> :cda and member_confirm_resolved_at <=> :crs, updated_at, :now),
                        status = :st, is_late_canceled = :late, scheduled_started_at = :ss, scheduled_ended_at = :se, round = :round, rescheduled_at = :resch,
                        started_at = :sa, ended_at = :ea, paused_at = :pa, paused_seconds = :ps,
                        member_confirm_status = :cs, member_confirm_requested_at = :cra, member_confirm_due_at = :cda, member_confirm_resolved_at = :crs where id = :id""")
                    .param("cs", confirmStatus, java.sql.Types.VARCHAR).param("cra", confirmRequestedAt, java.sql.Types.TIMESTAMP)
                    .param("cda", confirmDueAt, java.sql.Types.TIMESTAMP).param("crs", confirmResolvedAt, java.sql.Types.TIMESTAMP)
                    .param("st", newStatus).param("late", late).param("ss", newSchedStart).param("se", newSchedEnd).param("round", round)
                    .param("resch", rescheduledAt, java.sql.Types.TIMESTAMP).param("sa", startedAt, java.sql.Types.TIMESTAMP).param("ea", endedAt, java.sql.Types.TIMESTAMP)
                    .param("pa", pausedAt, java.sql.Types.TIMESTAMP).param("ps", pausedSeconds).param("now", now).param("id", lessonId).update();
            if (notifyConfirm) {
                String trainerName = jdbc.sql("select name from trainers where id = :id").param("id", trainerId).query(String.class).single();
                notifier.send("user", List.of(jdbc.sql("select user_id from center_users where id = :id").param("id", id(lesson.get("center_user_id"))).query(Long.class).single()),
                        "LESSON_CONFIRM_REQUESTED", trainerName, "PT 수업을 받으셨나요? 확인해 주세요", "lesson", lessonId);
            }
            // 수업이 예정에서 벗어나거나 일정이 바뀌면 그 수업의 변경·취소 요청은 끝낸다 (나중에 예전 요청이 다시 승인되지 않게)
            if (!newStatus.equals(oldStatus) || startChanged) {
                jdbc.sql("update lesson_requests set status = 'REJECTED', reject_reason = '수업이 바뀌어 요청이 종료됐어요.', decided_at = :now, updated_at = :now where lesson_id = :id and status = 'PENDING' and type != 'RESTORE'")
                        .param("now", now).param("id", lessonId).update();
            }
            if (reverted) {
                jdbc.sql("delete from lesson_journals where lesson_id = :id").param("id", lessonId).update();
            }
            if (wasUsing && !uses(newStatus, late)) {
                jdbc.sql("update lessons set round = round - 1, updated_at = :now where pt_ticket_id = :t and (status != 'CANCELED' or is_late_canceled = 1) and round > :r")
                        .param("now", now).param("t", ticketId).param("r", round).update();
                if (canceledByUser && booking.get("pt_product_id") != null && "TRIAL".equals(ticket.get("type")) && !ticketTrashed
                        && usedCount(ticketId) == 0
                        && jdbc.sql("select count(*) from pt_bookings where pt_ticket_id = :t and status = 'PENDING'").param("t", ticketId).query(Long.class).single() == 0) {
                    jdbc.sql("update pt_tickets set deleted_at = :now, updated_at = :now where id = :t").param("now", now).param("t", ticketId).update();
                }
            }
            // 회원 신청내역과 예약 상세는 신청의 시각을 보여 주므로 승인된 신청도 같이 옮긴다. 회원의 1회 변경(rescheduled_at)은 쓰지 않은 것으로 둔다
            if (booking != null && "ACCEPTED".equals(booking.get("status")) && (startChanged || endChanged)) {
                jdbc.sql("update pt_bookings set scheduled_started_at = :s, scheduled_ended_at = :e, updated_at = :now where id = :id")
                        .param("s", newSchedStart).param("e", newSchedEnd).param("now", now).param("id", id(booking.get("id"))).update();
            }
            if (wasUnfinished && "CANCELED".equals(newStatus)) {
                String suffix = late == 1 ? " PT 수업이 취소되어 1회가 차감됐어요" : " PT 수업이 취소됐어요";
                notifier.sendLessonChange(lessonId, "LESSON_CANCELED", label -> label + suffix);
            } else if ("SCHEDULED".equals(newStatus) && startChanged) {
                notifier.sendLessonChange(lessonId, "LESSON_RESCHEDULED", label -> "PT 수업 시간이 바뀌었어요 · " + label);
            } else if ("COMPLETED".equals(newStatus) && !newStatus.equals(oldStatus)) {
                conversations.sendLessonNotice(lesson, "LESSON_ENDED");
            }
            return null;
        });
        if (rejected != null) {
            throw new FailedException(rejected);
        }
        Map<String, Object> shown = show(String.valueOf(lessonId));
        if (centerLoaded.get()) {
            // PHP 는 확인 요청 훅이 수업의 center 관계를 불러와 응답 center 에 싣는다
            ((Map<String, Object>) shown.get("data")).put("center", adminCenters.embedded(id(found.get(0).get("center_id"))));
        }
        return shown;
    }
}
