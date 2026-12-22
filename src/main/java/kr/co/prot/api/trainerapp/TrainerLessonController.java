package kr.co.prot.api.trainerapp;

import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.auth.Account;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.Paginator;
import kr.co.prot.api.common.Rules;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\Trainer\LessonController::index — 내 수업 일정, 회원별 PT 내역 (상세와 시작, 종료 등은 아직 PHP) */
@RestController
public class TrainerLessonController {

    private final JdbcClient jdbc;
    private final TrainerCenter trainerCenter;

    public TrainerLessonController(JdbcClient jdbc, TrainerCenter trainerCenter) {
        this.jdbc = jdbc;
        this.trainerCenter = trainerCenter;
    }

    @GetMapping("/api/trainer/lessons")
    Map<String, Object> index(@RequestParam Map<String, String> params, HttpServletRequest request) {
        Rules rules = new Rules(params, Map.of("per_page", "페이지 크기", "date", "날짜", "status", "상태")).dateYmd("date").in("status", List.of("SCHEDULED", "COMPLETED"))
                .integerBetween("center_user_id", Integer.MIN_VALUE, Integer.MAX_VALUE).integerBetween("per_page", 1, Integer.MAX_VALUE).integerBetween("page", 1, Integer.MAX_VALUE);
        rules.validate();
        Account trainer = CurrentAccount.get().orElseThrow();
        long centerId = trainerCenter.currentOrFail(trainer, request.getHeader("X-Center-Id"));
        Long centerUserId = null;
        if (rules.filled("center_user_id")) {
            centerUserId = Long.parseLong(rules.get("center_user_id").trim());
            boolean managed = jdbc.sql("select count(*) from center_users cu where cu.id = :cu and cu.center_id = :c and cu.deleted_at is null and exists (select 1 from trainer_users tu where tu.center_user_id = cu.id and tu.trainer_id = :t)")
                    .param("cu", centerUserId).param("c", centerId).param("t", trainer.id()).query(Long.class).single() > 0;
            if (!managed) {
                throw new FailedException("담당 회원이 아닙니다.");
            }
        }
        boolean hasDate = rules.filled("date");
        Map<String, Object> bind = new HashMap<>();
        bind.put("t", trainer.id());
        bind.put("c", centerId);
        StringBuilder day = new StringBuilder(" from lessons l where l.trainer_id = :t and l.center_id = :c and l.status != 'CANCELED'");
        if (centerUserId != null) {
            day.append(" and l.center_user_id = :cu");
            bind.put("cu", centerUserId);
        }
        if (hasDate) {
            LocalDate d = LocalDate.parse(rules.get("date"));
            day.append(" and l.scheduled_started_at >= :from and l.scheduled_started_at <= :to");
            bind.put("from", d.atStartOfDay());
            bind.put("to", d.atTime(23, 59, 59));
        }
        StringBuilder where = new StringBuilder(day);
        if (rules.filled("status")) {
            where.append("SCHEDULED".equals(rules.get("status")) ? " and l.status in ('SCHEDULED', 'IN_PROGRESS')" : " and l.status = 'COMPLETED'");
        }
        String dir = hasDate ? "asc" : "desc";
        int perPage = rules.filled("per_page") ? Integer.parseInt(rules.get("per_page")) : 10;
        int page = Paginator.pageOf(params.get("page"));
        long total = jdbc.sql("select count(*)" + where).params(bind).query(Long.class).single();
        List<Map<String, Object>> rows = jdbc.sql("select l.*, cu.name as cu_name" + where.toString().replace(" from lessons l ", " from lessons l join center_users cu on cu.id = l.center_user_id ")
                + " order by l.scheduled_started_at " + dir + ", l.id " + dir + " limit :limit offset :offset")
                .params(bind).param("limit", perPage).param("offset", (long) (page - 1) * perPage).query().listOfRows();
        Map<Long, Map<String, Object>> journals = journals(rows.stream().map(r -> ((Number) r.get("id")).longValue()).toList());
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> m = TrainerLessonView.of(r);
            Map<String, Object> cu = new LinkedHashMap<>();
            cu.put("id", ((Number) r.get("center_user_id")).longValue());
            cu.put("name", r.get("cu_name"));
            m.put("center_user", cu);
            m.put("journal", journals.get(((Number) r.get("id")).longValue()));
            items.add(m);
        }
        Map<String, Object> body = Paginator.of(items, total, page, perPage, request.getRequestURL().toString());
        if (hasDate) {
            List<String> statuses = jdbc.sql("select l.status" + day).params(bind).query(String.class).list();
            Map<String, Object> counts = new LinkedHashMap<>();
            counts.put("total", (long) statuses.size());
            counts.put("completed", statuses.stream().filter("COMPLETED"::equals).count());
            counts.put("scheduled", statuses.stream().filter(s -> "SCHEDULED".equals(s) || "IN_PROGRESS".equals(s)).count());
            body.put("counts", counts);
        }
        return body;
    }

    // LessonJournalResource (트레이너 경로, 세트만 실음): 총 볼륨까지
    private Map<Long, Map<String, Object>> journals(List<Long> lessonIds) {
        Map<Long, Map<String, Object>> out = new HashMap<>();
        if (lessonIds.isEmpty()) {
            return out;
        }
        for (Map<String, Object> j : jdbc.sql("select * from lesson_journals where lesson_id in (:ids)").param("ids", lessonIds).query().listOfRows()) {
            long id = ((Number) j.get("id")).longValue();
            double volume = jdbc.sql("select coalesce(sum(s.weight * s.reps), 0) from lesson_journal_sets s join lesson_journal_exercises e on e.id = s.lesson_journal_exercise_id where e.lesson_journal_id = :id")
                    .param("id", id).query(Double.class).single();
            Map<String, Object> jm = new LinkedHashMap<>();
            jm.put("id", id);
            jm.put("lesson_id", ((Number) j.get("lesson_id")).longValue());
            jm.put("routine_id", j.get("routine_id") == null ? null : ((Number) j.get("routine_id")).longValue());
            jm.put("body_part", j.get("body_part"));
            jm.put("review", j.get("review"));
            jm.put("link_url", j.get("link_url"));
            jm.put("saved_at", Dates.plain(j.get("saved_at")));
            jm.put("written_at", Dates.plain(j.get("written_at")));
            jm.put("created_at", Dates.isoUtc(Dates.plain(j.get("created_at"))));
            jm.put("updated_at", Dates.isoUtc(Dates.plain(j.get("updated_at"))));
            jm.put("total_volume", volume);
            out.put(((Number) j.get("lesson_id")).longValue(), jm);
        }
        return out;
    }
}
