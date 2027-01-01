package kr.co.prot.api.owner;

import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.ModelNotFoundException;
import kr.co.prot.api.common.Paginator;
import kr.co.prot.api.common.Rules;
import kr.co.prot.api.routine.RoutineController;
import kr.co.prot.api.trainerapp.TrainerLessonController;
import kr.co.prot.api.trainerapp.TrainerLessonView;
import kr.co.prot.api.trainerapp.TrainerUserController;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\Owner\TrainerUserController — 대표 웹 트레이너 관리의 회원 리스트, 회원 정보, PT 내역, 작성된 루틴 */
@RestController
public class OwnerTrainerUserController {

    private static final List<String> STATUSES = List.of("ACTIVE", "EXPIRING", "EXPIRED", "NEW");

    private final JdbcClient jdbc;
    private final OwnerCenter ownerCenter;
    private final OwnerMemberView members;
    private final TrainerUserController trainerUsers;
    private final TrainerLessonController trainerLessons;
    private final RoutineController routines;

    public OwnerTrainerUserController(JdbcClient jdbc, OwnerCenter ownerCenter, OwnerMemberView members, TrainerUserController trainerUsers,
                                      TrainerLessonController trainerLessons, RoutineController routines) {
        this.jdbc = jdbc;
        this.ownerCenter = ownerCenter;
        this.members = members;
        this.trainerUsers = trainerUsers;
        this.trainerLessons = trainerLessons;
        this.routines = routines;
    }

    // 모델 바인딩(없으면 404) 뒤 지금 센터 소속인지 본다. 돌려주는 값은 소속 행
    private Map<String, Object> centerTrainer(String idText, HttpServletRequest request) {
        List<Map<String, Object>> found = idText.matches("\\d{1,18}") ? jdbc.sql("select * from center_trainers where id = :id").param("id", Long.parseLong(idText)).query().listOfRows() : List.of();
        if (found.isEmpty()) {
            throw new ModelNotFoundException("App\\Models\\CenterTrainer", idText);
        }
        return found.get(0);
    }

    private void checkMine(Map<String, Object> ct, HttpServletRequest request) {
        long centerId = ownerCenter.currentOrFail(CurrentAccount.get().orElseThrow(), request.getHeader("X-Center-Id"));
        if (((Number) ct.get("center_id")).longValue() != centerId) {
            throw new FailedException("자기 센터 트레이너만 관리할 수 있습니다.");
        }
    }

    private long centerUserId(String idText) {
        List<Map<String, Object>> found = idText.matches("\\d{1,18}") ? jdbc.sql("select id from center_users where id = :id and deleted_at is null").param("id", Long.parseLong(idText)).query().listOfRows() : List.of();
        if (found.isEmpty()) {
            throw new ModelNotFoundException("App\\Models\\CenterUser", idText);
        }
        return Long.parseLong(idText);
    }

    private void checkManaged(Map<String, Object> ct, long centerUserId) {
        if (trainerUsers.detail(((Number) ct.get("trainer_id")).longValue(), ((Number) ct.get("center_id")).longValue(), centerUserId) == null) {
            throw new FailedException("이 트레이너의 담당 회원이 아닙니다.");
        }
    }

    @GetMapping("/api/owner/center-trainers/{id}/users")
    Map<String, Object> users(@PathVariable("id") String id, @RequestParam Map<String, String> params, HttpServletRequest request) {
        Map<String, Object> ct = centerTrainer(id, request);
        Rules rules = new Rules(params, Map.of("per_page", "페이지 크기", "word", "검색어", "status", "상태", "sort", "정렬")).in("status", STATUSES).in("sort", TrainerUserController.SORTS).string("word", 50)
                .integerBetween("page", 1, Integer.MAX_VALUE).integerBetween("per_page", 1, Integer.MAX_VALUE);
        rules.validate();
        checkMine(ct, request);
        return trainerUsers.list(rules, params, request, ((Number) ct.get("trainer_id")).longValue(), ((Number) ct.get("center_id")).longValue());
    }

    @GetMapping("/api/owner/center-trainers/{id}/users/{userId}")
    Map<String, Object> user(@PathVariable("id") String id, @PathVariable("userId") String userId, HttpServletRequest request) {
        Map<String, Object> ct = centerTrainer(id, request);
        long cu = centerUserId(userId);
        checkMine(ct, request);
        Map<String, Object> data = trainerUsers.detail(((Number) ct.get("trainer_id")).longValue(), ((Number) ct.get("center_id")).longValue(), cu);
        if (data == null) {
            throw new FailedException("이 트레이너의 담당 회원이 아닙니다.");
        }
        // 대체 트레이너를 정하는 곳. 다른 트레이너에게 넘긴 수업도 다시 바꿀 수 있게 이 센터의 예정 수업을 모두 싣는다
        data.put("upcoming_lessons", jdbc.sql("select l.id, l.trainer_id, t.name as trainer_name, date_format(l.scheduled_started_at, '%Y-%m-%d %H:%i:%s') as scheduled_started_at"
                        + " from lessons l join trainers t on t.id = l.trainer_id where l.center_user_id = :cu and l.center_id = :c and l.status = 'SCHEDULED' and l.scheduled_started_at > :now order by l.scheduled_started_at limit 20")
                .param("cu", cu).param("c", ((Number) ct.get("center_id")).longValue()).param("now", java.time.LocalDateTime.now(kr.co.prot.api.common.Dates.SEOUL)).query().listOfRows());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", data);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }

    @GetMapping("/api/owner/center-trainers/{id}/users/{userId}/lessons")
    Map<String, Object> lessons(@PathVariable("id") String id, @PathVariable("userId") String userId, @RequestParam Map<String, String> params, HttpServletRequest request) {
        Map<String, Object> ct = centerTrainer(id, request);
        long cu = centerUserId(userId);
        Rules rules = new Rules(params, Map.of("per_page", "페이지 크기")).integerBetween("page", 1, Integer.MAX_VALUE).integerBetween("per_page", 1, Integer.MAX_VALUE);
        rules.validate();
        checkMine(ct, request);
        checkManaged(ct, cu);
        long trainerId = ((Number) ct.get("trainer_id")).longValue();
        int perPage = rules.filled("per_page") ? Integer.parseInt(rules.get("per_page")) : 10;
        int page = Paginator.pageOf(params.get("page"));
        String where = " from lessons where trainer_id = :t and center_user_id = :cu and status = 'COMPLETED'";
        long total = jdbc.sql("select count(*)" + where).param("t", trainerId).param("cu", cu).query(Long.class).single();
        List<Map<String, Object>> rows = jdbc.sql("select *" + where + " order by scheduled_started_at desc, id desc limit :limit offset :offset")
                .param("t", trainerId).param("cu", cu).param("limit", perPage).param("offset", (long) (page - 1) * perPage).query().listOfRows();
        Map<Long, Map<String, Object>> journals = trainerLessons.journals(rows.stream().map(r -> ((Number) r.get("id")).longValue()).toList());
        Map<String, Object> member = OwnerMemberView.withUser(members.byIds(List.of(cu)).get(cu));
        member.remove("user");
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> m = TrainerLessonView.of(r);
            m.remove("memo"); // 대표 경로는 수업 메모를 내려주지 않는다
            m.put("center_user", member);
            m.put("journal", journals.get(((Number) r.get("id")).longValue()));
            items.add(m);
        }
        return Paginator.of(items, total, page, perPage, request.getRequestURL().toString());
    }

    @GetMapping("/api/owner/center-trainers/{id}/users/{userId}/routines")
    Map<String, Object> routineList(@PathVariable("id") String id, @PathVariable("userId") String userId, @RequestParam Map<String, String> params, HttpServletRequest request) {
        Map<String, Object> ct = centerTrainer(id, request);
        long cu = centerUserId(userId);
        Rules rules = new Rules(params, Map.of("per_page", "페이지 크기")).integerBetween("page", 1, Integer.MAX_VALUE).integerBetween("per_page", 1, Integer.MAX_VALUE);
        rules.validate();
        checkMine(ct, request);
        checkManaged(ct, cu);
        long trainerId = ((Number) ct.get("trainer_id")).longValue();
        int perPage = rules.filled("per_page") ? Integer.parseInt(rules.get("per_page")) : 10;
        int page = Paginator.pageOf(params.get("page"));
        String where = " from routines where center_user_id = :cu and trainer_id = :t and deleted_at is null and is_draft = 0";
        long total = jdbc.sql("select count(*)" + where).param("cu", cu).param("t", trainerId).query(Long.class).single();
        List<Map<String, Object>> rows = jdbc.sql("select *" + where + " order by created_at desc, id desc limit :limit offset :offset")
                .param("cu", cu).param("t", trainerId).param("limit", perPage).param("offset", (long) (page - 1) * perPage).query().listOfRows();
        Map<Long, List<Map<String, Object>>> ex = routines.exercises(rows.stream().map(r -> ((Number) r.get("id")).longValue()).toList());
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            items.add(routines.resource(r, ex.getOrDefault(((Number) r.get("id")).longValue(), List.of()), true));
        }
        return Paginator.of(items, total, page, perPage, request.getRequestURL().toString());
    }
}
