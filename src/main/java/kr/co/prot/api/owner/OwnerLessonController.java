package kr.co.prot.api.owner;

import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.Rules;
import kr.co.prot.api.common.ModelNotFoundException;
import kr.co.prot.api.lesson.LessonController;
import kr.co.prot.api.notification.Notifier;
import kr.co.prot.api.trainer.TrainerSummaries;
import kr.co.prot.api.trainerapp.TrainerLessonController;
import kr.co.prot.api.trainerapp.TrainerLessonView;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\Owner\LessonController::show 와 CenterAppStatController::show (링크 미리보기는 PHP) */
@RestController
public class OwnerLessonController {

    private final JdbcClient jdbc;
    private final OwnerCenter ownerCenter;
    private final OwnerMemberView members;
    private final TrainerSummaries trainers;
    private final LessonController lessons;

    private final org.springframework.transaction.support.TransactionTemplate tx;
    private final Notifier notifier;

    public OwnerLessonController(JdbcClient jdbc, OwnerCenter ownerCenter, OwnerMemberView members, TrainerSummaries trainers, LessonController lessons,
                                 org.springframework.transaction.support.TransactionTemplate tx, Notifier notifier) {
        this.tx = tx;
        this.notifier = notifier;
        this.jdbc = jdbc;
        this.ownerCenter = ownerCenter;
        this.members = members;
        this.trainers = trainers;
        this.lessons = lessons;
    }

    @GetMapping("/api/owner/lessons/{id}")
    Map<String, Object> show(@PathVariable("id") String idText, HttpServletRequest request) {
        List<Map<String, Object>> found = idText.matches("\\d{1,18}") ? jdbc.sql("select * from lessons where id = :id").param("id", Long.parseLong(idText)).query().listOfRows() : List.of();
        if (found.isEmpty()) {
            throw new ModelNotFoundException("App\\Models\\Lesson", idText);
        }
        long centerId = ownerCenter.currentOrFail(CurrentAccount.get().orElseThrow(), request.getHeader("X-Center-Id"));
        Map<String, Object> r = found.get(0);
        if (((Number) r.get("center_id")).longValue() != centerId) {
            throw new FailedException("자기 센터 수업만 볼 수 있습니다.");
        }
        long cuId = ((Number) r.get("center_user_id")).longValue();
        long trainerId = ((Number) r.get("trainer_id")).longValue();
        Map<String, Object> m = TrainerLessonView.of(r);
        m.remove("memo");
        Map<String, Object> member = OwnerMemberView.withUser(members.byIds(List.of(cuId)).get(cuId));
        member.remove("user");
        m.put("center_user", member);
        m.put("trainer", trainers.byIdsWithContact(List.of(trainerId)).get(trainerId));
        Map<String, Object> j = jdbc.sql("select * from lesson_journals where lesson_id = :id").param("id", ((Number) r.get("id")).longValue()).query().listOfRows().stream().findFirst().orElse(null);
        if (j == null) {
            m.put("journal", null);
        } else {
            long jid = ((Number) j.get("id")).longValue();
            Map<String, Object> jm = TrainerLessonController.journalBase(j);
            List<Map<String, Object>> exs = lessons.exercises(List.of(jid), true).getOrDefault(jid, List.of());
            if (j.get("written_at") == null) {
                // LessonJournalResource: 작성완료 전에는 후기, 링크, 저장 시각, 코멘트를 내려주지 않는다 (트레이너 경로만 보인다)
                jm.put("review", null);
                jm.put("link_url", null);
                jm.remove("saved_at");
                exs.forEach(e -> e.put("comment", null));
            }
            jm.put("exercises", exs);
            m.put("journal", jm);
        }
        return ok(m);
    }

    // LessonResource (대표 경로): 회원과 트레이너를 싣고 일지는 싣지 않는다
    private Map<String, Object> confirmItem(Map<String, Object> r) {
        long cuId = ((Number) r.get("center_user_id")).longValue();
        long trainerId = ((Number) r.get("trainer_id")).longValue();
        Map<String, Object> m = TrainerLessonView.of(r);
        m.remove("memo");
        Map<String, Object> member = OwnerMemberView.withUser(members.byIds(List.of(cuId)).get(cuId));
        member.remove("user");
        m.put("center_user", member);
        m.put("trainer", trainers.byIdsWithContact(List.of(trainerId)).get(trainerId));
        return m;
    }

    @GetMapping("/api/owner/lesson-confirmations")
    Map<String, Object> confirmations(HttpServletRequest request) {
        long centerId = ownerCenter.currentOrFail(CurrentAccount.get().orElseThrow(), request.getHeader("X-Center-Id"));
        List<Map<String, Object>> rows = jdbc.sql("select * from lessons where center_id = :c and member_confirm_status = 'DISPUTED' order by scheduled_started_at, id").param("c", centerId).query().listOfRows();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("data", rows.stream().map(this::confirmItem).toList());
        return body;
    }

    /** is_deducted 1 이면 수업한 것으로 차감하고, 0 이면 수업을 취소해 회차를 돌려준다 */
    @org.springframework.web.bind.annotation.PatchMapping("/api/owner/lessons/{id}/confirmation")
    Map<String, Object> confirm(@PathVariable("id") String idText, @org.springframework.web.bind.annotation.RequestBody(required = false) Map<String, Object> in, HttpServletRequest request) {
        List<Map<String, Object>> found = idText.matches("\\d{1,18}") ? jdbc.sql("select * from lessons where id = :id").param("id", Long.parseLong(idText)).query().listOfRows() : List.of();
        if (found.isEmpty()) {
            throw new ModelNotFoundException("App\\Models\\Lesson", idText);
        }
        Rules r = Rules.ofBody(in, Map.of("is_deducted", "is deducted"));
        r.required("is_deducted").bool("is_deducted");
        r.validate();
        long centerId = ownerCenter.currentOrFail(CurrentAccount.get().orElseThrow(), request.getHeader("X-Center-Id"));
        if (((Number) found.get(0).get("center_id")).longValue() != centerId) {
            throw new FailedException("자기 헬스장 수업만 처리할 수 있습니다.");
        }
        long id = ((Number) found.get(0).get("id")).longValue();
        boolean deducted = "1".equals(r.get("is_deducted"));
        String rejected = tx.execute(st -> {
            jdbc.sql("select id from center_users where id = :id for update").param("id", ((Number) found.get(0).get("center_user_id")).longValue()).query().listOfRows();
            Map<String, Object> lesson = jdbc.sql("select * from lessons where id = :id for update").param("id", id).query().listOfRows().get(0);
            if (!"DISPUTED".equals(lesson.get("member_confirm_status"))) {
                return "이미 처리한 수업입니다.";
            }
            java.time.LocalDateTime now = java.time.LocalDateTime.now(Dates.SEOUL).withNano(0);
            if (deducted) {
                jdbc.sql("update lessons set member_confirm_status = 'CONFIRMED', member_confirm_resolved_at = :now, updated_at = :now where id = :id").param("now", now).param("id", id).update();
                return null;
            }
            if (lesson.get("pt_ticket_id") != null) {
                jdbc.sql("select id from pt_tickets where id = :id for update").param("id", ((Number) lesson.get("pt_ticket_id")).longValue()).query().listOfRows();
            }
            // 끝난 수업이 아니게 되면 회원 확인 요청을 지운다
            jdbc.sql("update lessons set status = 'CANCELED', member_confirm_status = null, member_confirm_requested_at = null, member_confirm_due_at = null, member_confirm_resolved_at = null, updated_at = :now where id = :id").param("now", now).param("id", id).update();
            if (lesson.get("pt_ticket_id") != null && lesson.get("round") != null) {
                jdbc.sql("update lessons set round = round - 1, updated_at = :now where pt_ticket_id = :t and round > :round and (status != 'CANCELED' or is_late_canceled = 1)")
                        .param("t", ((Number) lesson.get("pt_ticket_id")).longValue()).param("round", ((Number) lesson.get("round")).intValue()).param("now", now).update();
            }
            return null;
        });
        if (rejected != null) {
            throw new FailedException(rejected);
        }
        notifyDecision(id, deducted);
        return ok(confirmItem(jdbc.sql("select * from lessons where id = :id").param("id", id).query().listOfRows().get(0)));
    }

    // 판정 결과를 회원과 트레이너에게 알린다 (PHP 에는 없는 알림). PHP 도 같은 알림 목록을 읽고 모르는 종류에서 오류가 나므로 있는 종류를 쓴다
    private void notifyDecision(long lessonId, boolean deducted) {
        Map<String, Object> l = jdbc.sql("""
                select l.trainer_id, l.pt_ticket_id, t.name trainer_name, cu.user_id, cu.name member_name, date_format(l.scheduled_started_at, '%c월 %e일') day
                from lessons l join center_users cu on cu.id = l.center_user_id join trainers t on t.id = l.trainer_id where l.id = :id""")
                .param("id", lessonId).query().singleRow();
        String round = l.get("pt_ticket_id") == null ? "" : deducted ? " (PT 1회 차감)" : " (PT 1회 복구)";
        // 알림 카드는 한 줄이라 뒤가 잘릴 수 있으니 결과(와 PT 회차)를 앞에 두고 날짜를 뒤에 둔다
        String message = (deducted ? "완료로" : "미진행으로") + " 처리됐어요" + round + " · " + l.get("day") + " 수업";
        if (l.get("user_id") != null) {
            notifier.send("user", List.of(((Number) l.get("user_id")).longValue()), deducted ? "LESSON_ENDED" : "LESSON_RESTORED", (String) l.get("trainer_name"), message, "lesson", lessonId);
        }
        notifier.send("trainer", List.of(((Number) l.get("trainer_id")).longValue()), "LESSON_CONFIRM_DISPUTED", (String) l.get("member_name"), message, "lesson", lessonId);
    }

    @GetMapping("/api/owner/center/app-stats")
    Map<String, Object> appStats(HttpServletRequest request) {
        long centerId = ownerCenter.currentOrFail(CurrentAccount.get().orElseThrow(), request.getHeader("X-Center-Id"));
        LocalDate today = LocalDate.now(Dates.SEOUL);
        List<Map<String, Object>> periods = new java.util.ArrayList<>();
        for (int days : new int[] {7, 30}) {
            LocalDate from = today.minusDays(days - 1);
            long members = jdbc.sql("""
                    select count(distinct cu.user_id) from center_app_usages u join center_users cu on cu.id = u.center_user_id
                    where u.center_id = :c and u.platform in ('IOS', 'ANDROID') and u.used_on >= :from""").param("c", centerId).param("from", from).query(Long.class).single();
            long clicks = jdbc.sql("select count(*) from app_install_clicks where center_id = :c and created_at >= :from").param("c", centerId).param("from", from.atStartOfDay()).query(Long.class).single();
            Map<String, Object> p = new LinkedHashMap<>();
            p.put("days", days);
            p.put("app_member_count", members > 0 && members < 5 ? null : (Object) members);
            p.put("install_click_count", clicks);
            periods.add(p);
        }
        return ok(Map.of("periods", periods));
    }

    private static Map<String, Object> ok(Object data) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", data);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }
}
