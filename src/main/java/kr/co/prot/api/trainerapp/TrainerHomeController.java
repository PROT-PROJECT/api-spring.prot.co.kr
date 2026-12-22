package kr.co.prot.api.trainerapp;

import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.auth.Account;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.common.Dates;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\Trainer\HomeController::index — 홈의 읽지 않은 대화 수와 다음 수업 카드 */
@RestController
public class TrainerHomeController {

    private final JdbcClient jdbc;
    private final TrainerCenter trainerCenter;

    public TrainerHomeController(JdbcClient jdbc, TrainerCenter trainerCenter) {
        this.jdbc = jdbc;
        this.trainerCenter = trainerCenter;
    }

    @GetMapping("/api/trainer/home")
    Map<String, Object> index(HttpServletRequest request) {
        Account trainer = CurrentAccount.get().orElseThrow();
        Long centerId = trainerCenter.current(trainer, request.getHeader("X-Center-Id"));
        Map<String, Object> data = new LinkedHashMap<>();
        if (centerId == null) {
            data.put("unread_conversation_count", 0);
            data.put("next_lesson", null);
            return ok(data);
        }
        data.put("unread_conversation_count", jdbc.sql("""
                select count(*) from conversations c where c.center_id = :c and c.trainer_id = :t and c.type in ('USER_TRAINER', 'OWNER_TRAINER')
                and exists (select 1 from messages m where m.conversation_id = c.id and m.read_at is null and not (m.sender_type = 'trainer' and m.sender_id = :t))""")
                .param("c", centerId).param("t", trainer.id()).query(Long.class).single());
        data.put("next_lesson", nextLesson(trainer.id(), centerId));
        return ok(data);
    }

    // 진행 중 수업이 먼저, 없으면 오늘 예정 수업 가운데 예약 시간이 끝나지 않은 가장 빠른 수업
    private Map<String, Object> nextLesson(long trainerId, long centerId) {
        Map<String, Object> row = jdbc.sql("select * from lessons where trainer_id = :t and center_id = :c and status = 'IN_PROGRESS' limit 1")
                .param("t", trainerId).param("c", centerId).query().listOfRows().stream().findFirst().orElse(null);
        if (row == null) {
            LocalDate today = LocalDate.now(Dates.SEOUL);
            row = jdbc.sql("select * from lessons where trainer_id = :t and center_id = :c and status = 'SCHEDULED' and scheduled_ended_at > :now and scheduled_started_at >= :f and scheduled_started_at <= :to order by scheduled_started_at, id limit 1")
                    .param("t", trainerId).param("c", centerId).param("now", LocalDateTime.now(Dates.SEOUL)).param("f", today.atStartOfDay()).param("to", today.atTime(23, 59, 59))
                    .query().listOfRows().stream().findFirst().orElse(null);
        }
        if (row == null) {
            return null;
        }
        Map<String, Object> m = TrainerLessonView.of(row);
        Map<String, Object> cu = jdbc.sql("select id, name from center_users where id = :id").param("id", ((Number) row.get("center_user_id")).longValue()).query().listOfRows().get(0);
        Map<String, Object> member = new LinkedHashMap<>();
        member.put("id", ((Number) cu.get("id")).longValue());
        member.put("name", cu.get("name"));
        m.put("center_user", member);
        return m;
    }

    @GetMapping("/api/trainer/settlement")
    Map<String, Object> settlement(HttpServletRequest request) {
        Account trainer = CurrentAccount.get().orElseThrow();
        Long centerId = trainerCenter.current(trainer, request.getHeader("X-Center-Id"));
        Map<String, Object> d = new LinkedHashMap<>();
        if (centerId == null) {
            d.put("lesson_count", 0);
            d.put("payment_count", 0);
            d.put("settlement_amount", 0);
            return ok(d);
        }
        LocalDate first = LocalDate.now(Dates.SEOUL).withDayOfMonth(1);
        LocalDate last = first.plusMonths(1).minusDays(1);
        Map<String, Object> sum = jdbc.sql("""
                select count(*) c, coalesce(sum((t.price - t.price % t.lesson_count) / t.lesson_count), 0) amount
                from lessons l join pt_tickets t on t.id = l.pt_ticket_id
                where l.trainer_id = :t and l.center_id = :c and l.status = 'COMPLETED' and l.scheduled_started_at between :f and :to""")
                .param("t", trainer.id()).param("c", centerId).param("f", first.atStartOfDay()).param("to", last.atTime(23, 59, 59)).query().listOfRows().get(0);
        long payments = jdbc.sql("select count(*) from payments where trainer_id = :t and center_id = :c and paid_at between :f and :to")
                .param("t", trainer.id()).param("c", centerId).param("f", first.atStartOfDay()).param("to", last.atTime(23, 59, 59)).query(Long.class).single();
        d.put("lesson_count", ((Number) sum.get("c")).longValue());
        d.put("payment_count", payments);
        d.put("settlement_amount", ((Number) sum.get("amount")).longValue());
        return ok(d);
    }

    private static Map<String, Object> ok(Object data) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", data);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }
}
