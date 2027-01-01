package kr.co.prot.api.ptbooking;

import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.auth.Account;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.ModelNotFoundException;
import kr.co.prot.api.common.Rules;
import kr.co.prot.api.notification.Notifier;
import kr.co.prot.api.owner.OwnerCenter;
import kr.co.prot.api.trainerapp.TrainerCenter;
import kr.co.prot.api.trainerapp.TrainerLessonController;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * 회원의 확정 수업 시간 변경 요청(트레이너 승인)과, 마감한 수업의 트레이너 회차 복구 요청(대표 승인, 요청은 TrainerLessonController).
 * 시간 변경은 승인 전까지 원래 예약을 그대로 두고, 원래 시각과 바꿀 시각 중 이른 수업 30분 전까지 답이 없으면 끝난다.
 * 취소 마감 안의 취소는 요청 없이 바로 한다 (PtBookingWriteController::cancel). 잠그는 순서는 직접 변경, 회차 복구와 같고 요청 행이 마지막이다.
 */
@RestController
public class LessonRequestController {

    private static final DateTimeFormatter WHEN = DateTimeFormatter.ofPattern("M월 d일 HH:mm");

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final Notifier notifier;
    private final OwnerCenter ownerCenter;
    private final TrainerCenter trainerCenter;
    private final PtBookingController bookings;
    private final TrainerLessonController lessons;

    public LessonRequestController(JdbcClient jdbc, TransactionTemplate tx, Notifier notifier, OwnerCenter ownerCenter, TrainerCenter trainerCenter,
                                   PtBookingController bookings, TrainerLessonController lessons) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.notifier = notifier;
        this.ownerCenter = ownerCenter;
        this.trainerCenter = trainerCenter;
        this.bookings = bookings;
        this.lessons = lessons;
    }

    /** 승인 마감: 원래 시각과 바꿀 시각 중 이른 쪽의 30분 전 */
    public static LocalDateTime deadline(LocalDateTime original, LocalDateTime requested) {
        return (requested.isBefore(original) ? requested : original).minusMinutes(30);
    }

    // ---- 회원 ----

    @PostMapping("/api/pt-bookings/{id}/change-requests")
    Map<String, Object> store(@PathVariable("id") String idText, @RequestBody(required = false) Map<String, Object> body) {
        long id = number(idText);
        Map<String, Object> first = myBooking(id, idText);
        // 예전 화면은 취소도 요청으로 보낸다
        if (body != null && "CANCEL".equals(body.get("type"))) {
            throw new FailedException("취소는 승인 없이 바로 할 수 있어요. 화면을 새로고침한 뒤 취소해 주세요.");
        }
        Rules rules = Rules.ofBody(body, Map.of("date", "날짜", "start_time", "시작 시간", "reason", "사유"));
        rules.required("date").dateYmd("date").required("start_time").string("start_time", 5);
        rules.string("reason", 200);
        rules.validate();
        if (!rules.get("start_time").matches("([01]\\d|2[0-3]):[0-5]\\d")) {
            throw new FailedException("예약할 수 없는 시간입니다. 다른 시간을 골라 주세요.");
        }
        String rejected = tx.execute(st -> {
            Locked locked = lock(number(first.get("trainer_id")), id);
            Map<String, Object> b = locked.booking();
            Map<String, Object> lesson = locked.lesson();
            if (!"ACCEPTED".equals(b.get("status")) || lesson == null) {
                return "확정된 예약만 요청할 수 있습니다.";
            }
            LocalDateTime now = now();
            long lessonId = number(lesson.get("id"));
            LocalDateTime startedAt = time(lesson.get("scheduled_started_at"));
            for (Map<String, Object> pending : jdbc.sql("select id, requested_started_at from lesson_requests where lesson_id = :l and type = 'RESCHEDULE' and status = 'PENDING' for update")
                    .param("l", lessonId).query().listOfRows()) {
                if (deadline(startedAt, time(pending.get("requested_started_at"))).isAfter(now)) {
                    return "이미 승인을 기다리는 요청이 있어요.";
                }
                close(number(pending.get("id")), "EXPIRED", null, now);
            }
            String blocked = bookings.rescheduleRejected(b);
            if (blocked == null) {
                blocked = bookings.moveRejected(b, locked.ticket(), LocalDate.parse(rules.get("date")), rules.get("start_time"));
            }
            if (blocked != null) {
                return blocked;
            }
            LocalDateTime requested = PtBookingController.startOf(LocalDate.parse(rules.get("date")), rules.get("start_time"));
            if (!deadline(startedAt, requested).isAfter(now)) {
                return "승인 마감(이른 수업 30분 전)이 지나 요청할 수 없어요.";
            }
            jdbc.sql("insert into lesson_requests (center_id, type, lesson_id, pt_booking_id, center_user_id, trainer_id, reason, requested_started_at, is_late, status, created_at, updated_at) values (:c, 'RESCHEDULE', :l, :b, :cu, :t, :r, :s, 0, 'PENDING', :now, :now)")
                    .param("c", b.get("center_id")).param("l", lessonId).param("b", id).param("cu", b.get("center_user_id")).param("t", b.get("trainer_id"))
                    .param("r", rules.get("reason"), java.sql.Types.VARCHAR).param("s", requested).param("now", now).update();
            notifyTrainer(number(b.get("trainer_id")), number(b.get("center_user_id")), id, "PT 시간 변경 요청이 들어왔어요 · " + requested.format(WHEN));
            return null;
        });
        if (rejected != null) {
            throw new FailedException(rejected);
        }
        return ok(null);
    }

    @DeleteMapping("/api/pt-bookings/{id}/change-requests")
    Map<String, Object> withdraw(@PathVariable("id") String idText) {
        long id = number(idText);
        Map<String, Object> b = myBooking(id, idText);
        String rejected = tx.execute(st -> {
            // 요청 행만 잠근다. 승인과 겹치면 먼저 끝난 쪽이 남는다
            String waiting = "select id from lesson_requests where pt_booking_id = :b and type = 'RESCHEDULE' and status = 'PENDING' for update";
            List<Map<String, Object>> pending = jdbc.sql(waiting).param("b", id).query().listOfRows();
            if (pending.isEmpty()) {
                return "철회할 요청이 없어요. 이미 처리됐을 수 있어요.";
            }
            // 마감이 지난 요청은 철회가 아니라 만료로 남긴다 (정기 작업이 꺼져 있어도)
            pending.forEach(r -> expire(number(r.get("id"))));
            pending = jdbc.sql(waiting).param("b", id).query().listOfRows();
            if (pending.isEmpty()) {
                return "승인 마감이 지난 요청이에요.";
            }
            LocalDateTime now = now();
            pending.forEach(r -> close(number(r.get("id")), "WITHDRAWN", null, now));
            notifyTrainer(number(b.get("trainer_id")), number(b.get("center_user_id")), id, "PT 시간 변경 요청을 철회했어요");
            return null;
        });
        if (rejected != null) {
            throw new FailedException(rejected);
        }
        return ok(null);
    }

    // ---- 트레이너 ----

    /** 지금 센터의 내 시간 변경 요청. 기다리는 요청을 먼저, 끝난 요청(승인, 거절, 철회, 수업 취소, 마감)은 최근 2주까지 */
    @GetMapping("/api/trainer/change-requests")
    Map<String, Object> trainerIndex(HttpServletRequest request) {
        Account trainer = CurrentAccount.get().orElseThrow();
        long centerId = trainerCenter.currentOrFail(trainer, request.getHeader("X-Center-Id"));
        LocalDateTime now = now();
        List<Map<String, Object>> rows = jdbc.sql("""
                select r.id, r.pt_booking_id, r.status, r.reason, r.reject_reason, r.requested_started_at, r.created_at,
                       l.status as lesson_status, l.scheduled_started_at, l.scheduled_ended_at, cu.name as member_name
                from lesson_requests r join lessons l on l.id = r.lesson_id join center_users cu on cu.id = r.center_user_id
                where r.trainer_id = :t and r.center_id = :c and r.type = 'RESCHEDULE' and (r.status = 'PENDING' or r.created_at >= :since)
                order by r.status = 'PENDING' desc, r.id desc""")
                .param("t", trainer.id()).param("c", centerId).param("since", now.minusDays(14)).query().listOfRows();
        return ok(rows.stream().map(r -> {
            LocalDateTime startedAt = time(r.get("scheduled_started_at"));
            LocalDateTime requested = time(r.get("requested_started_at"));
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", number(r.get("id")));
            m.put("pt_booking_id", number(r.get("pt_booking_id")));
            String status = statusNow((String) r.get("status"), (String) r.get("lesson_status"), startedAt, requested, now);
            boolean waiting = "PENDING".equals(status);
            m.put("status", status);
            m.put("member_name", r.get("member_name"));
            // 승인되면 수업 시각이 바뀌어 원래 시각이 남지 않는다. 원래 시각과 마감은 기다리는 요청에만 싣는다
            m.put("scheduled_started_at", waiting ? Dates.plain(r.get("scheduled_started_at")) : null);
            m.put("requested_started_at", Dates.plain(r.get("requested_started_at")));
            m.put("lesson_minutes", java.time.Duration.between(startedAt, time(r.get("scheduled_ended_at"))).toMinutes());
            m.put("approval_deadline_at", waiting ? Dates.plain(deadline(startedAt, requested)) : null);
            m.put("reason", r.get("reason"));
            m.put("reject_reason", r.get("reject_reason"));
            m.put("created_at", Dates.plain(r.get("created_at")));
            return m;
        }).toList());
    }

    /** 저장된 상태에 마감과 수업 상태를 반영한다 (정기 작업이 아직 닫지 않은 요청) */
    static String statusNow(String status, String lessonStatus, LocalDateTime startedAt, LocalDateTime requested, LocalDateTime now) {
        if (!"PENDING".equals(status)) {
            return status;
        }
        if ("CANCELED".equals(lessonStatus)) {
            return "CANCELED";
        }
        return "SCHEDULED".equals(lessonStatus) && deadline(startedAt, requested).isAfter(now) ? "PENDING" : "EXPIRED";
    }

    @PostMapping("/api/trainer/change-requests/{id}/approve")
    Map<String, Object> accept(@PathVariable("id") String idText, HttpServletRequest request) {
        return answer(idText, request, true, null);
    }

    @PostMapping("/api/trainer/change-requests/{id}/reject")
    Map<String, Object> decline(@PathVariable("id") String idText, @RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        Rules rules = Rules.ofBody(body, Map.of("reason", "거절 사유"));
        rules.string("reason", 200);
        rules.validate();
        return answer(idText, request, false, rules.get("reason"));
    }

    private Map<String, Object> answer(String idText, HttpServletRequest request, boolean approve, String rejectReason) {
        Account trainer = CurrentAccount.get().orElseThrow();
        long centerId = trainerCenter.currentOrFail(trainer, request.getHeader("X-Center-Id"));
        long id = number(idText);
        // 잠글 행을 알아내는 조회는 트랜잭션 밖에서 한다
        Map<String, Object> found = jdbc.sql("select pt_booking_id from lesson_requests where id = :id and trainer_id = :t and center_id = :c and type = 'RESCHEDULE'")
                .param("id", id).param("t", trainer.id()).param("c", centerId).query().listOfRows().stream().findFirst()
                .orElseThrow(() -> new ModelNotFoundException("App\\Models\\LessonRequest", idText));
        String rejected = tx.execute(st -> {
            Locked locked = lock(trainer.id(), number(found.get("pt_booking_id")));
            Map<String, Object> r = jdbc.sql("select * from lesson_requests where id = :id for update").param("id", id).query().listOfRows().get(0);
            if (!"PENDING".equals(r.get("status"))) {
                return switch ((String) r.get("status")) {
                    case "WITHDRAWN" -> "회원이 철회한 요청이에요.";
                    case "CANCELED" -> "수업이 취소돼 끝난 요청이에요.";
                    case "EXPIRED" -> "승인 마감이 지난 요청이에요.";
                    default -> "이미 처리한 요청이에요.";
                };
            }
            Map<String, Object> b = locked.booking();
            Map<String, Object> lesson = locked.lesson();
            LocalDateTime now = now();
            if (!"ACCEPTED".equals(b.get("status")) || lesson == null || !"SCHEDULED".equals(lesson.get("status"))) {
                close(id, lesson != null && !"CANCELED".equals(lesson.get("status")) ? "EXPIRED" : "CANCELED", null, now);
                return "수업 상태가 바뀌어 처리할 수 없는 요청이에요.";
            }
            LocalDateTime startedAt = time(lesson.get("scheduled_started_at"));
            LocalDateTime requested = time(r.get("requested_started_at"));
            if (!deadline(startedAt, requested).isAfter(now)) {
                close(id, "EXPIRED", null, now);
                notifyExpired(r, startedAt);
                return "승인 마감이 지나 원래 시간에 수업이 진행돼요.";
            }
            if (approve) {
                String start = String.format("%02d:%02d", requested.getHour(), requested.getMinute());
                String blocked = bookings.unusable(b);
                if (blocked == null) {
                    blocked = bookings.moveRejected(b, locked.ticket(), requested.toLocalDate(), start);
                }
                if (blocked != null) {
                    return "희망 시간으로 바꿀 수 없어 원래 예약을 유지해요. " + blocked;
                }
                bookings.move(b, lesson, requested.toLocalDate(), start);
                // 수업 시각이 바뀌어 남지 않으므로 회원 승인 상세에 보일 바꾸기 전 시각을 적어 둔다
                jdbc.sql("update lesson_requests set previous_started_at = :p where id = :id").param("p", startedAt).param("id", id).update();
            }
            close(id, approve ? "APPROVED" : "REJECTED", rejectReason, now);
            notifyMember(r, approve ? "PT 시간 변경 요청이 승인됐어요 · " + requested.format(WHEN)
                    : "PT 시간 변경 요청이 거절됐어요. 원래 시간 " + startedAt.format(WHEN) + "에 수업해요" + (rejectReason == null ? "" : " · " + rejectReason));
            return null;
        });
        if (rejected != null) {
            throw new FailedException(rejected);
        }
        return ok(null);
    }

    /** 승인 마감이 지난 요청을 닫고 원래 시간을 알린다 (정기 작업). 수업이 취소·시작됐으면 알림 없이 닫는다 */
    public void expire(long id) {
        tx.executeWithoutResult(st -> {
            Map<String, Object> r = jdbc.sql("select * from lesson_requests where id = :id for update").param("id", id).query().listOfRows().get(0);
            if (!"PENDING".equals(r.get("status"))) {
                return;
            }
            Map<String, Object> lesson = jdbc.sql("select status, scheduled_started_at from lessons where id = :id").param("id", number(r.get("lesson_id"))).query().singleRow();
            LocalDateTime startedAt = time(lesson.get("scheduled_started_at"));
            LocalDateTime now = now();
            String status = statusNow("PENDING", (String) lesson.get("status"), startedAt, time(r.get("requested_started_at")), now);
            if ("PENDING".equals(status)) {
                return;
            }
            close(id, status, null, now);
            if ("SCHEDULED".equals(lesson.get("status"))) {
                notifyExpired(r, startedAt);
            }
        });
    }

    private void notifyExpired(Map<String, Object> r, LocalDateTime startedAt) {
        String message = "승인 마감이 지나 시간 변경 요청이 끝났어요. 원래 시간 " + startedAt.format(WHEN) + "에 수업해요";
        notifyMember(r, message);
        notifyTrainer(number(r.get("trainer_id")), number(r.get("center_user_id")), number(r.get("pt_booking_id")), message);
    }

    // ---- 대표 (회차 복구) ----

    @GetMapping("/api/owner/lesson-requests")
    Map<String, Object> index(HttpServletRequest request) {
        long centerId = centerId(request);
        List<Map<String, Object>> rows = jdbc.sql("""
                select r.id, r.type, r.reason, r.created_at, r.lesson_id, l.scheduled_started_at, cu.name as member_name, t.name as trainer_name,
                       (select count(*) from settlement_items s where s.lesson_id = r.lesson_id) as settled
                from lesson_requests r join lessons l on l.id = r.lesson_id join center_users cu on cu.id = r.center_user_id join trainers t on t.id = r.trainer_id
                where r.center_id = :c and r.status = 'PENDING' and r.type = 'RESTORE' order by r.id""").param("c", centerId).query().listOfRows();
        return ok(rows.stream().map(r -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", number(r.get("id")));
            m.put("type", r.get("type"));
            m.put("lesson_id", number(r.get("lesson_id")));
            m.put("member_name", r.get("member_name"));
            m.put("trainer_name", r.get("trainer_name"));
            m.put("scheduled_started_at", Dates.plain(r.get("scheduled_started_at")));
            m.put("reason", r.get("reason"));
            m.put("is_settled", number(r.get("settled")) > 0 ? 1 : 0);
            m.put("created_at", Dates.plain(r.get("created_at")));
            return m;
        }).toList());
    }

    @PostMapping("/api/owner/lesson-requests/{id}/approve")
    Map<String, Object> approve(@PathVariable("id") String idText, HttpServletRequest request) {
        return decide(idText, request, null);
    }

    @PostMapping("/api/owner/lesson-requests/{id}/reject")
    Map<String, Object> reject(@PathVariable("id") String idText, @RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        Rules rules = Rules.ofBody(body, Map.of("reason", "반려 사유"));
        rules.required("reason").string("reason", 200);
        rules.validate();
        return decide(idText, request, rules.get("reason"));
    }

    // rejectReason 이 null 이면 승인이다
    private Map<String, Object> decide(String idText, HttpServletRequest request, String rejectReason) {
        long centerId = centerId(request);
        long id = number(idText);
        // 잠글 행을 알아내는 조회는 트랜잭션 밖에서 한다
        Map<String, Object> found = jdbc.sql("select * from lesson_requests where id = :id and center_id = :c and type = 'RESTORE'").param("id", id).param("c", centerId).query().listOfRows().stream().findFirst()
                .orElseThrow(() -> new ModelNotFoundException("App\\Models\\LessonRequest", idText));
        boolean approve = rejectReason == null;
        String rejected = tx.execute(st -> {
            Map<String, Object> lesson = null;
            if (approve) {
                jdbc.sql("select id from center_users where id = :id for update").param("id", number(found.get("center_user_id"))).query().listOfRows();
                jdbc.sql("select id from centers where id = :id for update").param("id", centerId).query().listOfRows();
                lesson = jdbc.sql("select * from lessons where id = :id for update").param("id", number(found.get("lesson_id"))).query().listOfRows().get(0);
            }
            Map<String, Object> r = jdbc.sql("select * from lesson_requests where id = :id for update").param("id", id).query().listOfRows().get(0);
            if (!"PENDING".equals(r.get("status"))) {
                return "이미 처리한 요청입니다.";
            }
            // 그사이 지점이 이관됐으면 이전 대표의 결정은 반영하지 않는다
            if (!ownerCenter.isStillOwned(centerId, CurrentAccount.get().orElseThrow().id())) {
                return "지점을 관리할 수 없어요. 새로고침해 주세요.";
            }
            LocalDateTime now = now();
            if (approve) {
                String blocked = lessons.restoreApproved(lesson, (String) r.get("reason"));
                if (blocked != null) {
                    return blocked;
                }
            }
            close(id, approve ? "APPROVED" : "REJECTED", rejectReason, now);
            // 회차 복구는 트레이너의 요청이다. 복구되면 회원에게는 복구 알림이 간다
            String memberName = jdbc.sql("select name from center_users where id = :id").param("id", number(r.get("center_user_id"))).query(String.class).single();
            notifier.send("trainer", List.of(number(r.get("trainer_id"))), "LESSON_REQUEST_ANSWERED", memberName,
                    "회차 복구 요청이 " + (approve ? "승인됐어요" : "반려됐어요 · " + rejectReason), "lesson", number(r.get("lesson_id")));
            return null;
        });
        if (rejected != null) {
            throw new FailedException(rejected);
        }
        return ok(null);
    }

    // ---- 공통 ----

    private void close(long id, String status, String rejectReason, LocalDateTime now) {
        jdbc.sql("update lesson_requests set status = :s, reject_reason = :r, decided_at = :now, updated_at = :now where id = :id")
                .param("s", status).param("r", rejectReason, java.sql.Types.VARCHAR).param("now", now).param("id", id).update();
    }

    private void notifyTrainer(long trainerId, long centerUserId, long bookingId, String message) {
        String memberName = jdbc.sql("select name from center_users where id = :id").param("id", centerUserId).query(String.class).single();
        notifier.send("trainer", Collections.singletonList(trainerId), "PT_BOOKING_RESCHEDULED", memberName, message, "pt_booking", bookingId);
    }

    private void notifyMember(Map<String, Object> r, String message) {
        Map<String, Object> names = jdbc.sql("select t.name as trainer_name, cu.user_id from trainers t, center_users cu where t.id = :t and cu.id = :cu")
                .param("t", number(r.get("trainer_id"))).param("cu", number(r.get("center_user_id"))).query().singleRow();
        if (names.get("user_id") != null) {
            notifier.send("user", List.of(number(names.get("user_id"))), "LESSON_REQUEST_ANSWERED", (String) names.get("trainer_name"), message, "lesson", number(r.get("lesson_id")));
        }
    }

    private Map<String, Object> myBooking(long id, String idText) {
        Map<String, Object> b = jdbc.sql("select trainer_id, center_user_id from pt_bookings where id = :id").param("id", id).query().listOfRows().stream().findFirst()
                .orElseThrow(() -> new ModelNotFoundException("App\\Models\\PtBooking", idText));
        Account user = CurrentAccount.get().orElseThrow();
        if (jdbc.sql("select count(*) from center_users where id = :id and user_id = :u").param("id", number(b.get("center_user_id"))).param("u", user.id()).query(Long.class).single() == 0) {
            throw new FailedException("내 신청만 바꿀 수 있습니다.");
        }
        return b;
    }

    private record Locked(Map<String, Object> booking, Map<String, Object> ticket, Map<String, Object> lesson) {
    }

    // 트레이너, 신청, 명부 행, 이용권, 수업 순서로 잡는다 (PtBookingController::reschedule 과 같다)
    private Locked lock(long trainerId, long bookingId) {
        jdbc.sql("select id from trainers where id = :id and deleted_at is null for update").param("id", trainerId).query().listOfRows();
        Map<String, Object> b = jdbc.sql("select * from pt_bookings where id = :id for update").param("id", bookingId).query().listOfRows().get(0);
        jdbc.sql("select id from center_users where id = :id for update").param("id", number(b.get("center_user_id"))).query().listOfRows();
        Map<String, Object> ticket = b.get("pt_ticket_id") == null ? null
                : jdbc.sql("select * from pt_tickets where id = :id for update").param("id", number(b.get("pt_ticket_id"))).query().listOfRows().get(0);
        Map<String, Object> lesson = jdbc.sql("select * from lessons where pt_booking_id = :id for update").param("id", bookingId).query().listOfRows().stream().findFirst().orElse(null);
        return new Locked(b, ticket, lesson);
    }

    private long centerId(HttpServletRequest request) {
        return ownerCenter.currentOrFail(CurrentAccount.get().orElseThrow(), request.getHeader("X-Center-Id"));
    }

    private static LocalDateTime now() {
        return LocalDateTime.now(Dates.SEOUL).withNano(0);
    }

    private static LocalDateTime time(Object v) {
        return v instanceof java.sql.Timestamp t ? t.toLocalDateTime() : (LocalDateTime) v;
    }

    private static long number(Object v) {
        return ((Number) v).longValue();
    }

    private static long number(String idText) {
        return idText.matches("\\d{1,18}") ? Long.parseLong(idText) : -1;
    }

    private static Map<String, Object> ok(Object data) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", data);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }
}
