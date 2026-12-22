package kr.co.prot.api.owner;

import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.ModelNotFoundException;
import kr.co.prot.api.lesson.LessonController;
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

    public OwnerLessonController(JdbcClient jdbc, OwnerCenter ownerCenter, OwnerMemberView members, TrainerSummaries trainers, LessonController lessons) {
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
            jm.put("exercises", lessons.exercises(List.of(jid), true).getOrDefault(jid, List.of()));
            m.put("journal", jm);
        }
        return ok(m);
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
