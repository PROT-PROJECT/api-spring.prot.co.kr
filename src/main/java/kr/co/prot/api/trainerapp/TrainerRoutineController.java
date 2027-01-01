package kr.co.prot.api.trainerapp;

import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.auth.Account;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.ModelNotFoundException;
import kr.co.prot.api.common.Paginator;
import kr.co.prot.api.common.Rules;
import kr.co.prot.api.routine.RoutineController;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\Trainer\RoutineController::index, show, ExerciseController::index, LibraryExerciseController::index (저장은 PHP) */
@RestController
public class TrainerRoutineController {

    private static final String NOT_MANAGED = "담당 회원이 아닙니다.";
    private static final List<String> PARTS = List.of("LOWER", "UPPER", "CHEST", "BACK", "SHOULDER", "CORE", "FULL_BODY", "CARDIO");

    private final JdbcClient jdbc;
    private final TrainerCenter trainerCenter;
    private final RoutineController routines;

    public TrainerRoutineController(JdbcClient jdbc, TrainerCenter trainerCenter, RoutineController routines) {
        this.jdbc = jdbc;
        this.trainerCenter = trainerCenter;
        this.routines = routines;
    }

    @GetMapping("/api/trainer/routines")
    Map<String, Object> index(@RequestParam Map<String, String> params, HttpServletRequest request) {
        Rules rules = new Rules(params, Map.of("per_page", "페이지 크기")).required("center_user_id").integerBetween("center_user_id", Integer.MIN_VALUE, Integer.MAX_VALUE)
                .bool("is_draft").integerBetween("per_page", 1, Integer.MAX_VALUE).integerBetween("page", 1, Integer.MAX_VALUE);
        rules.validate();
        Account trainer = CurrentAccount.get().orElseThrow();
        long centerId = trainerCenter.currentOrFail(trainer, request.getHeader("X-Center-Id"));
        long centerUserId = Long.parseLong(rules.get("center_user_id").trim());
        requireManaged(trainer.id(), centerId, centerUserId);
        String draft = rules.filled("is_draft") ? " and is_draft = " + (rules.isTrue("is_draft") ? 1 : 0) : "";
        int perPage = rules.filled("per_page") ? Integer.parseInt(rules.get("per_page")) : 10;
        int page = Paginator.pageOf(params.get("page"));
        String where = " from routines where center_user_id = :cu and trainer_id = :t and deleted_at is null" + draft;
        long total = jdbc.sql("select count(*)" + where).param("cu", centerUserId).param("t", trainer.id()).query(Long.class).single();
        List<Map<String, Object>> rows = jdbc.sql("select *" + where + " order by created_at desc, id desc limit :limit offset :offset")
                .param("cu", centerUserId).param("t", trainer.id()).param("limit", perPage).param("offset", (long) (page - 1) * perPage).query().listOfRows();
        Map<Long, List<Map<String, Object>>> ex = routines.exercises(rows.stream().map(r -> ((Number) r.get("id")).longValue()).toList());
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            items.add(routines.resource(r, ex.getOrDefault(((Number) r.get("id")).longValue(), List.of()), true));
        }
        return Paginator.of(items, total, page, perPage, request.getRequestURL().toString());
    }

    @GetMapping("/api/trainer/routines/{id}")
    Map<String, Object> show(@PathVariable String id, HttpServletRequest request) {
        long routineId = id.matches("\\d{1,18}") ? Long.parseLong(id) : -1;
        List<Map<String, Object>> found = jdbc.sql("select * from routines where id = :id and deleted_at is null").param("id", routineId).query().listOfRows();
        if (found.isEmpty()) {
            throw new ModelNotFoundException("App\\Models\\Routine", id);
        }
        Account trainer = CurrentAccount.get().orElseThrow();
        Map<String, Object> r = found.get(0);
        if (((Number) r.get("trainer_id")).longValue() != trainer.id()) {
            throw new FailedException("본인이 작성한 일지만 볼 수 있습니다.");
        }
        long centerId = trainerCenter.currentOrFail(trainer, request.getHeader("X-Center-Id"));
        requireManaged(trainer.id(), centerId, ((Number) r.get("center_user_id")).longValue());
        List<Map<String, Object>> list = routines.exercises(List.of(routineId), true).getOrDefault(routineId, List.of());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", routines.resource(r, list, true));
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }

    @GetMapping("/api/trainer/exercises")
    Map<String, Object> exercises(@RequestParam Map<String, String> params, HttpServletRequest request) {
        return exerciseList(params, request, false);
    }

    @GetMapping("/api/trainer/library-exercises")
    Map<String, Object> library(@RequestParam Map<String, String> params, HttpServletRequest request) {
        return exerciseList(params, request, true);
    }

    private Map<String, Object> exerciseList(Map<String, String> params, HttpServletRequest request, boolean library) {
        Rules rules = new Rules(params, Map.of("per_page", "페이지 크기")).in("part", PARTS).string("word", 500)
                .integerBetween("per_page", 1, Integer.MAX_VALUE).integerBetween("page", 1, Integer.MAX_VALUE);
        rules.validate();
        Account trainer = CurrentAccount.get().orElseThrow();
        long centerId = trainerCenter.currentOrFail(trainer, request.getHeader("X-Center-Id"));
        // cx 는 이 센터의 보유 기구 행. 분류와 이름은 센터가 따로 정한 값이 있으면 그것을 쓴다
        StringBuilder where = new StringBuilder(" from exercises e left join center_exercises cx on cx.exercise_id = e.id and cx.center_id = :c where e.deleted_at is null");
        Map<String, Object> bind = new java.util.HashMap<>();
        bind.put("c", centerId);
        if (!library) {
            where.append(" and cx.id is not null");
        }
        if (rules.filled("part")) {
            where.append(" and coalesce(cx.part, e.part) = :part");
            bind.put("part", rules.get("part"));
        }
        if (rules.filled("word")) {
            where.append(" and (e.name like :w or cx.custom_name like :w or e.equipment like :w)");
            bind.put("w", "%" + rules.get("word") + "%");
        }
        int perPage = rules.filled("per_page") ? Integer.parseInt(rules.get("per_page")) : 10;
        int page = Paginator.pageOf(params.get("page"));
        long total = jdbc.sql("select count(*)" + where).params(bind).query(Long.class).single();
        String owned = library ? ", cx.id is not null as is_owned" : "";
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : jdbc.sql("select e.*, coalesce(cx.part, e.part) as center_part, coalesce(cx.custom_name, e.name) as center_name" + owned + where + " order by " + (library ? "is_owned, " : "") + "e.`order`, e.id limit :limit offset :offset")
                .params(bind).param("limit", perPage).param("offset", (long) (page - 1) * perPage).query().listOfRows()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", ((Number) r.get("id")).longValue());
            m.put("name", r.get("center_name"));
            m.put("equipment", r.get("equipment"));
            m.put("part", r.get("center_part"));
            m.put("order", ((Number) r.get("order")).longValue());
            if (library) {
                Object o = r.get("is_owned");
                m.put("is_owned", (o instanceof Boolean b ? b : ((Number) o).intValue() != 0) ? 1 : 0);
            }
            items.add(m);
        }
        return Paginator.of(items, total, page, perPage, request.getRequestURL().toString());
    }

    // ApiController::getManagedCenterUserOrFail
    private void requireManaged(long trainerId, long centerId, long centerUserId) {
        boolean ok = jdbc.sql("select count(*) from center_users cu where cu.id = :cu and cu.center_id = :c and cu.deleted_at is null and exists (select 1 from trainer_users tu where tu.center_user_id = cu.id and tu.trainer_id = :t)")
                .param("cu", centerUserId).param("c", centerId).param("t", trainerId).query(Long.class).single() > 0;
        if (!ok) {
            throw new FailedException(NOT_MANAGED);
        }
    }
}
