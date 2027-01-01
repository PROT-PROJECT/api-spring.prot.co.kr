package kr.co.prot.api.trainerapp;

import kr.co.prot.api.contract.Contracts;
import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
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
import kr.co.prot.api.pause.MembershipPauseService;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\Trainer\DirectLessonController — 트레이너가 담당 회원의 수업을 예약 신청 없이 바로 등록한다 (PHP PR #19) */
@RestController
public class TrainerDirectLessonController {

    private static final String PENDING_CONFLICT = "그 시간에 대기 중인 예약 신청이 있어요. 신청을 먼저 처리해 주세요.";
    private static final DateTimeFormatter DATETIME = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss").withResolverStyle(java.time.format.ResolverStyle.STRICT);
    private static final String USES = "(l.status != 'CANCELED' or l.is_late_canceled = 1)";

    private final JdbcClient jdbc;
    private final TrainerCenter trainerCenter;
    private final TransactionTemplate tx;
    private final Notifier notifier;
    private final MembershipPauseService pauses;

    private final Contracts contracts;

    public TrainerDirectLessonController(JdbcClient jdbc, TrainerCenter trainerCenter, TransactionTemplate tx, Notifier notifier, MembershipPauseService pauses, Contracts contracts) {
        this.contracts = contracts;
        this.pauses = pauses;
        this.jdbc = jdbc;
        this.trainerCenter = trainerCenter;
        this.tx = tx;
        this.notifier = notifier;
    }

    // ApiController::getManagedCenterUserOrFail — 지금 센터에서 내가 담당하는 회원 (명부 행)
    private Map<String, Object> managed(String idText, Account trainer, HttpServletRequest request) {
        long centerId = trainerCenter.currentOrFail(trainer, request.getHeader("X-Center-Id"));
        long id = idText.matches("\\d{1,18}") ? Long.parseLong(idText) : -1;
        List<Map<String, Object>> rows = jdbc.sql("""
                select cu.* from center_users cu where cu.id = :id and cu.center_id = :c and cu.deleted_at is null
                  and exists (select 1 from trainer_users tu where tu.center_user_id = cu.id and tu.trainer_id = :t)""")
                .param("id", id).param("c", centerId).param("t", trainer.id()).query().listOfRows();
        if (rows.isEmpty()) {
            throw new FailedException("담당 회원이 아닙니다.");
        }
        return rows.get(0);
    }

    private long uses(long ticketId) {
        return jdbc.sql("select count(*) from lessons l where l.pt_ticket_id = :t and " + USES).param("t", ticketId).query(Long.class).single();
    }

    private long deducted(long ticketId) {
        return jdbc.sql("select count(*) from lessons l where l.pt_ticket_id = :t and (l.is_late_canceled = 1 or (l.status = 'COMPLETED' and (l.member_confirm_status is null or l.member_confirm_status in ('CONFIRMED', 'AUTO_CONFIRMED'))))")
                .param("t", ticketId).query(Long.class).single();
    }

    private long pending(long ticketId) {
        return jdbc.sql("select count(*) from pt_bookings where pt_ticket_id = :t and status = 'PENDING'").param("t", ticketId).query(Long.class).single();
    }

    @GetMapping("/api/trainer/users/{id}/direct-lesson")
    Map<String, Object> options(@PathVariable String id, HttpServletRequest request) {
        Account trainer = CurrentAccount.get().orElseThrow();
        Map<String, Object> member = managed(id, trainer, request);
        long centerId = ((Number) member.get("center_id")).longValue();
        List<Map<String, Object>> tickets = new ArrayList<>();
        // 남은 회차를 모두 예약해 둔 이용권도 보여 줘야 회차 부족으로 안내된다
        for (Map<String, Object> t : jdbc.sql("""
                select t.* from pt_tickets t
                where t.center_user_id = :cu and t.trainer_id = :tr and t.refunded_at is null and t.deleted_at is null and t.expired_on >= :today
                  and ((select count(*) from lessons l where l.pt_ticket_id = t.id and (l.status != 'CANCELED' or l.is_late_canceled = 1)) < t.lesson_count
                       or exists (select 1 from lessons l where l.pt_ticket_id = t.id and l.status in ('SCHEDULED', 'IN_PROGRESS')))
                order by t.id""").param("cu", ((Number) member.get("id")).longValue()).param("tr", trainer.id()).param("today", java.time.LocalDate.now(Dates.SEOUL)).query().listOfRows()) {
            long ticketId = ((Number) t.get("id")).longValue();
            long lessonCount = ((Number) t.get("lesson_count")).longValue();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", ticketId);
            m.put("name", t.get("name"));
            m.put("lesson_minutes", ((Number) t.get("lesson_minutes")).intValue());
            m.put("remaining_count", lessonCount - deducted(ticketId));
            m.put("bookable_count", Math.max(0, lessonCount - uses(ticketId) - pending(ticketId)));
            if (contracts.isTicketUnsigned(ticketId)) {
                m.put("is_unsigned", 1);
            }
            tickets.add(m);
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("member_name", member.get("name"));
        data.put("center_name", jdbc.sql("select name from centers where id = :id").param("id", centerId).query(String.class).single());
        data.put("tickets", tickets);
        return ok(data);
    }

    @PostMapping("/api/trainer/users/{id}/direct-lesson")
    Map<String, Object> store(@PathVariable String id, @RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        Rules rules = Rules.ofBody(body, Map.of());
        rules.required("pt_ticket_id").integerWithin("pt_ticket_id", Integer.MIN_VALUE, Integer.MAX_VALUE);
        rules.required("scheduled_started_at");
        LocalDateTime startedAt = null;
        if (rules.filled("scheduled_started_at")) {
            try {
                startedAt = LocalDateTime.parse(rules.get("scheduled_started_at"), DATETIME);
            } catch (java.time.format.DateTimeParseException e) {
                rules.addErrorAlso("scheduled_started_at", "scheduled started at", ":attribute(은)는 Y-m-d H:i:s 형식과 일치하지 않습니다.");
            }
            // after:now 는 strtotime 으로 읽으므로 형식이 틀려도 읽히는 값(T 구분, 초 없음)은 시각만 본다
            LocalDateTime readable = startedAt;
            if (readable == null) {
                try {
                    String v = rules.get("scheduled_started_at").replace('T', ' ');
                    readable = LocalDateTime.parse(v.matches(".* \\d{1,2}:\\d{2}$") ? v + ":00" : v, java.time.format.DateTimeFormatter.ofPattern("uuuu-MM-dd H:mm:ss"));
                } catch (java.time.format.DateTimeParseException e) {
                    readable = null;
                }
            }
            if (readable == null || !readable.isAfter(LocalDateTime.now(Dates.SEOUL))) {
                rules.addErrorAlso("scheduled_started_at", "scheduled started at", ":attribute(은)는 now 이후여야 합니다.");
            }
        }
        if (body != null && body.get("memo") != null && !(body.get("memo") instanceof String)) {
            rules.addErrorAlso("memo", "memo", ":attribute(은)는 문자열이어야 합니다.");
        } else {
            rules.string("memo", 300);
        }
        rules.validate();
        Account trainer = CurrentAccount.get().orElseThrow();
        Map<String, Object> member = managed(id, trainer, request);
        LocalDateTime start = startedAt;
        Object[] created = new Object[1];
        String rejected = tx.execute(st -> {
            // 예약 수락과 같은 순서(트레이너, 명부 행, 이용권)로 잠근다
            jdbc.sql("select id from trainers where id = :id for update").param("id", trainer.id()).query().listOfRows();
            long memberId = ((Number) member.get("id")).longValue();
            jdbc.sql("select id from center_users where id = :id for update").param("id", memberId).query().listOfRows();
            // 확인한 뒤 잠그기 전에 동의 철회(퇴사)가 끝났을 수 있다
            if (!trainerCenter.canUse(trainer.id(), ((Number) member.get("center_id")).longValue())) {
                return "담당 회원이 아닙니다.";
            }
            List<Map<String, Object>> found = jdbc.sql("select * from pt_tickets where id = :id and center_user_id = :cu and trainer_id = :t and refunded_at is null and deleted_at is null for update")
                    .param("id", Long.parseLong(rules.get("pt_ticket_id"))).param("cu", memberId).param("t", trainer.id()).query().listOfRows();
            if (found.isEmpty()) {
                return "예약할 수 없는 상품입니다.";
            }
            Map<String, Object> ticket = found.get(0);
            long ticketId = ((Number) ticket.get("id")).longValue();
            if (contracts.isTicketUnsigned(ticketId)) {
                return "회원이 계약서에 서명한 뒤 등록할 수 있어요.";
            }
            LocalDateTime end = start.plusMinutes(((Number) ticket.get("lesson_minutes")).longValue());
            if (jdbc.sql("select count(*) from lessons where trainer_id = :t and status != 'CANCELED' and scheduled_started_at < :e and scheduled_ended_at > :s")
                    .param("t", trainer.id()).param("e", end).param("s", start).query(Long.class).single() > 0) {
                return "같은 시간에 다른 수업이 있습니다.";
            }
            if (jdbc.sql("select count(*) from pt_bookings where trainer_id = :t and status = 'PENDING' and scheduled_started_at < :e and scheduled_ended_at > :s")
                    .param("t", trainer.id()).param("e", end).param("s", start).query(Long.class).single() > 0) {
                return PENDING_CONFLICT;
            }
            long lessonCount = ((Number) ticket.get("lesson_count")).longValue();
            // 대기 신청이 쓸 횟수는 남겨 둔다
            if (lessonCount - uses(ticketId) - pending(ticketId) < 1) {
                return "남은 횟수가 없습니다.";
            }
            // PtTicket::getLessonRejectedMessage (환불, 삭제는 위에서 걸러진다)
            String day = start.toLocalDate().toString();
            if (pauses.blocked(memberId, start.toLocalDate())) {
                return "휴회 중인 날짜입니다.";
            }
            if (day.compareTo(String.valueOf(ticket.get("started_on"))) < 0 || day.compareTo(String.valueOf(ticket.get("expired_on"))) > 0) {
                return "이용권 기간 밖의 날짜입니다.";
            }
            LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
            GeneratedKeyHolder keys = new GeneratedKeyHolder();
            jdbc.sql("""
                    insert into lessons (center_id, center_user_id, trainer_id, pt_ticket_id, round, scheduled_started_at, scheduled_ended_at, status, memo, created_at, updated_at)
                    values (:c, :cu, :t, :tk, :round, :s, :e, 'SCHEDULED', :memo, :now, :now)""")
                    .param("c", member.get("center_id")).param("cu", memberId).param("t", trainer.id()).param("tk", ticketId).param("round", uses(ticketId) + 1)
                    .param("s", start).param("e", end).param("memo", rules.get("memo"), java.sql.Types.VARCHAR).param("now", now).update(keys);
            long lessonId = keys.getKey().longValue();
            created[0] = lessonId;
            if (member.get("user_id") != null) {
                notifier.send("user", List.of(((Number) member.get("user_id")).longValue()), "LESSON_REGISTERED", trainerName(trainer.id()) + " 트레이너",
                        label(start) + " PT 수업이 등록됐어요", "lesson", lessonId);
            }
            return null;
        });
        if (rejected != null) {
            throw new FailedException(rejected);
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("id", created[0]);
        return ok(data);
    }

    @DeleteMapping("/api/trainer/lessons/{id}/direct")
    Map<String, Object> destroy(@PathVariable String id) {
        long lessonId = id.matches("\\d{1,18}") ? Long.parseLong(id) : -1;
        if (jdbc.sql("select count(*) from lessons where id = :id").param("id", lessonId).query(Long.class).single() == 0) {
            throw new ModelNotFoundException("App\\Models\\Lesson", id);
        }
        Account trainer = CurrentAccount.get().orElseThrow();
        String rejected = tx.execute(st -> {
            jdbc.sql("select id from trainers where id = :id for update").param("id", trainer.id()).query().listOfRows();
            Map<String, Object> l = jdbc.sql("select * from lessons where id = :id for update").param("id", lessonId).query().listOfRows().get(0);
            if (((Number) l.get("trainer_id")).longValue() != trainer.id()) {
                return "본인 수업이 아닙니다.";
            }
            LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
            if (l.get("pt_booking_id") != null || !"SCHEDULED".equals(l.get("status")) || !((LocalDateTime) l.get("scheduled_started_at")).isAfter(now)) {
                return "직접 등록한 시작 전 수업만 취소할 수 있어요.";
            }
            jdbc.sql("update lessons set status = 'CANCELED', is_late_canceled = 0, updated_at = :now where id = :id").param("now", now).param("id", lessonId).update();
            // PtTicket::decrementRoundsAfter — 횟수를 쓴 수업만 센다
            long ticketId = ((Number) l.get("pt_ticket_id")).longValue();
            jdbc.sql("update lessons set round = round - 1, updated_at = :now where pt_ticket_id = :t and (status != 'CANCELED' or is_late_canceled = 1) and round > :r")
                    .param("now", now).param("t", ticketId).param("r", ((Number) l.get("round")).longValue()).update();
            Long userId = jdbc.sql("select user_id from center_users where id = :id").param("id", ((Number) l.get("center_user_id")).longValue()).query(Long.class).optional().orElse(null);
            if (userId != null) {
                LocalDateTime at = (LocalDateTime) l.get("scheduled_started_at");
                notifier.send("user", List.of(userId), "LESSON_REGISTERED", trainerName(trainer.id()) + " 트레이너",
                        label(at) + " PT 수업 등록이 취소됐어요", null, null);
            }
            return null;
        });
        if (rejected != null) {
            throw new FailedException(rejected);
        }
        return ok(null);
    }

    // PHP format('n월 j일 H:i')
    private static String label(LocalDateTime t) {
        return t.getMonthValue() + "월 " + t.getDayOfMonth() + "일 " + String.format("%02d:%02d", t.getHour(), t.getMinute());
    }

    private String trainerName(long trainerId) {
        return jdbc.sql("select name from trainers where id = :id").param("id", trainerId).query(String.class).single();
    }

    private static Map<String, Object> ok(Object data) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", data);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }
}
