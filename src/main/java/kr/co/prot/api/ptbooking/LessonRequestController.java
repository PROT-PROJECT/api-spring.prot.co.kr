package kr.co.prot.api.ptbooking;

import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDate;
import java.time.LocalDateTime;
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
import kr.co.prot.api.trainerapp.TrainerLessonController;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * 대표 승인이 있어야 바뀌는 요청. 회원의 확정된 예약 변경·취소와, 마감한 수업의 트레이너 회차 복구(요청은 TrainerLessonController).
 * 취소의 차감 여부는 요청한 때로 정해 대표의 답이 늦어도 회원이 손해 보지 않는다. 잠그는 순서는 직접 변경·취소, 회차 복구와 같고 요청 행이 마지막이다.
 */
@RestController
public class LessonRequestController {

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final Notifier notifier;
    private final OwnerCenter ownerCenter;
    private final PtBookingController bookings;
    private final PtBookingWriteController writes;
    private final TrainerLessonController lessons;

    public LessonRequestController(JdbcClient jdbc, TransactionTemplate tx, Notifier notifier, OwnerCenter ownerCenter, PtBookingController bookings,
                                   PtBookingWriteController writes, TrainerLessonController lessons) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.notifier = notifier;
        this.ownerCenter = ownerCenter;
        this.bookings = bookings;
        this.writes = writes;
        this.lessons = lessons;
    }

    @PostMapping("/api/pt-bookings/{id}/change-requests")
    Map<String, Object> store(@PathVariable("id") String idText, @RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        long id = idText.matches("\\d{1,18}") ? Long.parseLong(idText) : -1;
        Map<String, Object> first = jdbc.sql("select trainer_id, center_user_id from pt_bookings where id = :id").param("id", id).query().listOfRows().stream().findFirst()
                .orElseThrow(() -> new ModelNotFoundException("App\\Models\\PtBooking", idText));
        Rules rules = Rules.ofBody(body, Map.of("type", "요청 종류", "date", "날짜", "start_time", "시작 시간", "reason", "사유"));
        rules.required("type").in("type", List.of("RESCHEDULE", "CANCEL"));
        boolean moving = "RESCHEDULE".equals(rules.get("type"));
        if (moving) {
            rules.required("date").dateYmd("date").required("start_time").string("start_time", 5);
        }
        rules.string("reason", 200);
        rules.validate();
        if (moving && !rules.get("start_time").matches("([01]\\d|2[0-3]):[0-5]\\d")) {
            throw new FailedException("예약할 수 없는 시간입니다. 다른 시간을 골라 주세요.");
        }
        Account user = CurrentAccount.get().orElseThrow();
        if (jdbc.sql("select count(*) from center_users where id = :id and user_id = :u").param("id", number(first.get("center_user_id"))).param("u", user.id()).query(Long.class).single() == 0) {
            throw new FailedException("내 신청만 바꿀 수 있습니다.");
        }
        String rejected = tx.execute(st -> {
            Locked locked = lock(number(first.get("trainer_id")), id);
            Map<String, Object> b = locked.booking();
            if (!"ACCEPTED".equals(b.get("status"))) {
                return "확정된 예약만 요청할 수 있습니다.";
            }
            Map<String, Object> lesson = locked.lesson();
            long lessonId = number(lesson.get("id"));
            if (!jdbc.sql("select id from lesson_requests where lesson_id = :l and status = 'PENDING' for update").param("l", lessonId).query().listOfRows().isEmpty()) {
                return "이미 처리를 기다리는 요청이 있어요.";
            }
            LocalDateTime now = now();
            LocalDateTime startedAt = null;
            boolean late = false;
            if (moving) {
                String blocked = bookings.rescheduleRejected(b);
                if (blocked == null) {
                    blocked = bookings.moveRejected(b, locked.ticket(), LocalDate.parse(rules.get("date")), rules.get("start_time"));
                }
                if (blocked != null) {
                    return blocked;
                }
                startedAt = PtBookingController.startOf(LocalDate.parse(rules.get("date")), rules.get("start_time"));
            } else {
                String blocked = writes.cancelRejected(b, lesson, now);
                if (blocked != null) {
                    return blocked;
                }
                late = b.get("cancel_policy") == null && !now.isBefore(((LocalDateTime) lesson.get("scheduled_started_at")).minusHours(24));
            }
            jdbc.sql("insert into lesson_requests (center_id, type, lesson_id, pt_booking_id, center_user_id, trainer_id, reason, requested_started_at, is_late, status, created_at, updated_at) values (:c, :type, :l, :b, :cu, :t, :r, :s, :late, 'PENDING', :now, :now)")
                    .param("c", b.get("center_id")).param("type", rules.get("type")).param("l", lessonId).param("b", id).param("cu", b.get("center_user_id")).param("t", b.get("trainer_id"))
                    .param("r", rules.get("reason"), java.sql.Types.VARCHAR).param("s", startedAt, java.sql.Types.TIMESTAMP).param("late", late ? 1 : 0).param("now", now).update();
            long centerId = number(b.get("center_id"));
            Long ownerId = jdbc.sql("select owner_id from centers where id = :id").param("id", centerId).query(Long.class).single();
            String memberName = jdbc.sql("select name from center_users where id = :id").param("id", number(b.get("center_user_id"))).query(String.class).single();
            notifier.send("owner", Collections.singletonList(ownerId), "OWNER_LESSON_REQUESTED", "승인 요청이 들어왔습니다.",
                    memberName + " 회원 · 예약 " + (moving ? "변경" : "취소") + " 요청", "center", centerId);
            return null;
        });
        if (rejected != null) {
            throw new FailedException(rejected);
        }
        return ok(null);
    }

    @GetMapping("/api/owner/lesson-requests")
    Map<String, Object> index(HttpServletRequest request) {
        long centerId = centerId(request);
        List<Map<String, Object>> rows = jdbc.sql("""
                select r.id, r.type, r.reason, r.requested_started_at, r.created_at, r.lesson_id, l.scheduled_started_at, cu.name as member_name, t.name as trainer_name,
                       (select count(*) from settlement_items s where s.lesson_id = r.lesson_id) as settled
                from lesson_requests r join lessons l on l.id = r.lesson_id join center_users cu on cu.id = r.center_user_id join trainers t on t.id = r.trainer_id
                where r.center_id = :c and r.status = 'PENDING' and (r.type = 'RESTORE' or l.status = 'SCHEDULED') order by r.id""").param("c", centerId).query().listOfRows();
        return ok(rows.stream().map(r -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", number(r.get("id")));
            m.put("type", r.get("type"));
            m.put("lesson_id", number(r.get("lesson_id")));
            m.put("member_name", r.get("member_name"));
            m.put("trainer_name", r.get("trainer_name"));
            m.put("scheduled_started_at", Dates.plain(r.get("scheduled_started_at")));
            m.put("requested_started_at", Dates.plain(r.get("requested_started_at")));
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
        long id = idText.matches("\\d{1,18}") ? Long.parseLong(idText) : -1;
        // 잠글 행을 알아내는 조회는 트랜잭션 밖에서 한다
        Map<String, Object> found = jdbc.sql("select * from lesson_requests where id = :id and center_id = :c").param("id", id).param("c", centerId).query().listOfRows().stream().findFirst()
                .orElseThrow(() -> new ModelNotFoundException("App\\Models\\LessonRequest", idText));
        boolean approve = rejectReason == null;
        boolean restore = "RESTORE".equals(found.get("type"));
        String rejected = tx.execute(st -> {
            Locked locked = null;
            Map<String, Object> lesson = null;
            if (approve && restore) {
                jdbc.sql("select id from center_users where id = :id for update").param("id", number(found.get("center_user_id"))).query().listOfRows();
                jdbc.sql("select id from centers where id = :id for update").param("id", centerId).query().listOfRows();
                lesson = jdbc.sql("select * from lessons where id = :id for update").param("id", number(found.get("lesson_id"))).query().listOfRows().get(0);
            } else if (approve) {
                locked = lock(number(found.get("trainer_id")), number(found.get("pt_booking_id")));
                lesson = locked.lesson();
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
            if (approve && restore) {
                String blocked = lessons.restoreApproved(lesson, (String) r.get("reason"));
                if (blocked != null) {
                    return blocked;
                }
            } else if (approve) {
                Map<String, Object> b = locked.booking();
                if (!"ACCEPTED".equals(b.get("status")) || lesson == null || !"SCHEDULED".equals(lesson.get("status"))) {
                    return "그 사이 상태가 바뀐 수업이라 승인할 수 없어요. 반려해 주세요.";
                }
                if ("CANCEL".equals(r.get("type"))) {
                    writes.cancelAccepted(b, locked.ticket(), lesson, truthy(r.get("is_late")), now);
                } else {
                    LocalDateTime startedAt = (LocalDateTime) r.get("requested_started_at");
                    if (!startedAt.isAfter(now)) {
                        return "요청한 시간이 지났어요. 반려해 주세요.";
                    }
                    String start = String.format("%02d:%02d", startedAt.getHour(), startedAt.getMinute());
                    String blocked = bookings.moveRejected(b, locked.ticket(), startedAt.toLocalDate(), start);
                    if (blocked != null) {
                        return blocked;
                    }
                    bookings.move(b, lesson, startedAt.toLocalDate(), start);
                }
            }
            jdbc.sql("update lesson_requests set status = :s, reject_reason = :r, decided_at = :now, updated_at = :now where id = :id")
                    .param("s", approve ? "APPROVED" : "REJECTED").param("r", rejectReason, java.sql.Types.VARCHAR).param("now", now).param("id", id).update();
            notifyDecision(r, approve, rejectReason);
            return null;
        });
        if (rejected != null) {
            throw new FailedException(rejected);
        }
        return ok(null);
    }

    private void notifyDecision(Map<String, Object> r, boolean approve, String rejectReason) {
        String what = switch ((String) r.get("type")) {
            case "CANCEL" -> "예약 취소";
            case "RESCHEDULE" -> "예약 변경";
            default -> "회차 복구";
        };
        String message = what + " 요청이 " + (approve ? "승인됐어요" : "반려됐어요 · " + rejectReason);
        long lessonId = number(r.get("lesson_id"));
        Map<String, Object> names = jdbc.sql("select t.name as trainer_name, cu.name as member_name, cu.user_id from trainers t, center_users cu where t.id = :t and cu.id = :cu")
                .param("t", number(r.get("trainer_id"))).param("cu", number(r.get("center_user_id"))).query().singleRow();
        long trainerId = number(r.get("trainer_id"));
        // 회차 복구는 트레이너의 요청이다. 복구되면 회원에게는 복구 알림이 간다
        if ("RESTORE".equals(r.get("type"))) {
            notifier.send("trainer", List.of(trainerId), "LESSON_REQUEST_ANSWERED", (String) names.get("member_name"), message, "lesson", lessonId);
            return;
        }
        // 트레이너는 요청을 받은 적이 없어 바뀌었을 때만 알린다
        if (approve) {
            boolean cancel = "CANCEL".equals(r.get("type"));
            notifier.send("trainer", List.of(trainerId), cancel ? "PT_BOOKING_CANCELED" : "PT_BOOKING_RESCHEDULED", (String) names.get("member_name"),
                    cancel ? "PT 예약을 취소했어요" : "PT 예약 시간을 바꿨어요", "pt_booking", number(r.get("pt_booking_id")));
        }
        if (names.get("user_id") != null) {
            notifier.send("user", List.of(number(names.get("user_id"))), "LESSON_REQUEST_ANSWERED", (String) names.get("trainer_name"), message, "lesson", lessonId);
        }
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

    private static long number(Object v) {
        return ((Number) v).longValue();
    }

    private static boolean truthy(Object v) {
        return v instanceof Boolean b ? b : v != null && ((Number) v).intValue() == 1;
    }

    private static Map<String, Object> ok(Object data) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", data);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }
}
