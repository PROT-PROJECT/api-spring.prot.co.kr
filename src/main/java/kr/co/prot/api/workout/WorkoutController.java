package kr.co.prot.api.workout;

import jakarta.servlet.http.HttpServletRequest;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import kr.co.prot.api.auth.Account;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.center.CenterService;
import kr.co.prot.api.center.CurrentCenter;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.ModelNotFoundException;
import kr.co.prot.api.routine.RoutineController;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\WorkoutController::today, show — 홈 운동 카드의 오늘 상태와 운동 진행 상황 (시작, 일시정지, 종료, 세트 기록은 PHP) */
@RestController
public class WorkoutController {

    private final CurrentCenter currentCenter;
    private final CenterService centers;
    private final RoutineController routines;
    private final JdbcClient jdbc;

    public WorkoutController(CurrentCenter currentCenter, CenterService centers, RoutineController routines, JdbcClient jdbc) {
        this.currentCenter = currentCenter;
        this.centers = centers;
        this.routines = routines;
        this.jdbc = jdbc;
    }

    @GetMapping("/api/workouts/today")
    Map<String, Object> today(HttpServletRequest request) {
        Account user = CurrentAccount.get().orElseThrow();
        Long centerId = centers.respondedCenterId(user.id(), request.getHeader("X-Center-Id"));
        Long centerUserId = centerId == null ? null : jdbc.sql("select id from center_users where center_id = :c and user_id = :u and deleted_at is null")
                .param("c", centerId).param("u", user.id()).query(Long.class).optional().orElse(null);
        Map<String, Object> data = new LinkedHashMap<>();
        if (centerUserId == null) {
            data.put("status", "BEFORE");
            data.put("workout", null);
            data.put("ended_workout_id", null);
            data.put("ended_workout_routine_id", null);
            data.put("ended_workout_has_types", null);
            data.put("ended_workouts", List.of());
            data.put("is_checked_in", 0);
            return ok(data);
        }
        LocalDate today = LocalDate.now(Dates.SEOUL);
        LocalDateTime from = today.atStartOfDay();
        LocalDateTime to = today.atTime(23, 59, 59);
        Map<String, Object> inProgress = jdbc.sql("select * from workouts where center_user_id = :cu and ended_at is null and started_at between :f and :t order by started_at desc, id desc limit 1")
                .param("cu", centerUserId).param("f", from).param("t", to).query().listOfRows().stream().findFirst().orElse(null);
        Map<String, Object> ended = inProgress != null ? null : jdbc.sql("select * from workouts where center_user_id = :cu and ended_at is not null and started_at between :f and :t order by ended_at desc, id desc limit 1")
                .param("cu", centerUserId).param("f", from).param("t", to).query().listOfRows().stream().findFirst().orElse(null);
        data.put("status", inProgress != null ? "IN_PROGRESS" : ended != null ? "ENDED" : "BEFORE");
        if (inProgress == null) {
            data.put("workout", null);
        } else {
            Map<String, Object> w = new LinkedHashMap<>();
            w.put("id", id(inProgress));
            w.put("routine_id", inProgress.get("routine_id") == null ? null : ((Number) inProgress.get("routine_id")).longValue());
            w.put("started_at", Dates.plain(inProgress.get("started_at")));
            w.put("paused_at", Dates.plain(inProgress.get("paused_at")));
            w.put("elapsed_seconds", elapsed(inProgress));
            data.put("workout", w);
        }
        data.put("ended_workout_id", ended == null ? null : id(ended));
        data.put("ended_workout_routine_id", ended == null || ended.get("routine_id") == null ? null : ((Number) ended.get("routine_id")).longValue());
        data.put("ended_workout_has_types", ended == null ? null : ended.get("types") != null ? 1 : 0);
        // 오늘 시작해서 끝낸 운동 전부 (진행 중인 운동이 있어도 담긴다)
        List<Map<String, Object>> endedWorkouts = new java.util.ArrayList<>();
        for (Map<String, Object> e : jdbc.sql("select id, routine_id, types, started_at from workouts where center_user_id = :cu and ended_at is not null and started_at between :f and :t order by started_at, id")
                .param("cu", centerUserId).param("f", from).param("t", to).query().listOfRows()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id(e));
            m.put("routine_id", e.get("routine_id") == null ? null : ((Number) e.get("routine_id")).longValue());
            m.put("has_types", e.get("types") != null ? 1 : 0);
            m.put("started_at", Dates.plain(e.get("started_at")));
            endedWorkouts.add(m);
        }
        data.put("ended_workouts", endedWorkouts);
        data.put("is_checked_in", jdbc.sql("select count(*) from check_ins where center_user_id = :cu and checked_in_on = :d").param("cu", centerUserId).param("d", today).query(Long.class).single() > 0 ? 1 : 0);
        return ok(data);
    }

    @GetMapping("/api/workouts/{workout}")
    Map<String, Object> show(@PathVariable("workout") String idText, HttpServletRequest request) {
        long wid = idText.matches("\\d{1,18}") ? Long.parseLong(idText) : -1;
        Map<String, Object> w = jdbc.sql("select * from workouts where id = :id").param("id", wid).query().listOfRows().stream().findFirst().orElse(null);
        if (w == null) {
            throw new ModelNotFoundException("App\\Models\\Workout", idText);
        }
        Account user = CurrentAccount.get().orElseThrow();
        long centerId = currentCenter.idOrFail(user, request.getHeader("X-Center-Id"));
        long centerUserId = jdbc.sql("select id from center_users where center_id = :c and user_id = :u and deleted_at is null").param("c", centerId).param("u", user.id()).query(Long.class).single();
        if (((Number) w.get("center_user_id")).longValue() != centerUserId) {
            throw new FailedException("본인 운동 기록만 볼 수 있습니다.");
        }

        Map<String, Object> routine = null;
        List<Long> routineSetOrder = new ArrayList<>();
        if (w.get("routine_id") != null) {
            long rid = ((Number) w.get("routine_id")).longValue();
            Map<String, Object> row = jdbc.sql("select * from routines where id = :id").param("id", rid).query().listOfRows().get(0);
            List<Map<String, Object>> exercises = routines.exercises(List.of(rid), true).getOrDefault(rid, List.of());
            routine = routines.resource(row, exercises, false);
            for (Map<String, Object> e : exercises) {
                for (Object st : (List<?>) e.get("routine_sets")) {
                    routineSetOrder.add((Long) ((Map<?, ?>) st).get("id"));
                }
            }
        }
        List<Map<String, Object>> sets = new ArrayList<>();
        List<Long> done = new ArrayList<>();
        for (Map<String, Object> s : jdbc.sql("select * from workout_sets where workout_id = :id order by id").param("id", wid).query().listOfRows()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", ((Number) s.get("id")).longValue());
            m.put("workout_id", wid);
            Long rsId = s.get("routine_set_id") == null ? null : ((Number) s.get("routine_set_id")).longValue();
            m.put("routine_set_id", rsId);
            m.put("exercise_id", ((Number) s.get("exercise_id")).longValue());
            m.put("weight", ((java.math.BigDecimal) s.get("weight")).doubleValue());
            m.put("reps", ((Number) s.get("reps")).intValue());
            m.put("created_at", Dates.isoUtc(Dates.plain(s.get("created_at") instanceof java.sql.Timestamp t ? t.toLocalDateTime() : s.get("created_at"))));
            sets.add(m);
            if (rsId != null) {
                done.add(rsId);
            }
        }

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("id", wid);
        data.put("routine_id", w.get("routine_id") == null ? null : ((Number) w.get("routine_id")).longValue());
        data.put("started_at", Dates.plain(w.get("started_at")));
        data.put("ended_at", Dates.plain(w.get("ended_at")));
        data.put("paused_at", Dates.plain(w.get("paused_at")));
        data.put("elapsed_seconds", elapsed(w));
        data.put("types", types(w.get("types")));
        data.put("routine", routine);
        data.put("workout_sets", sets);
        data.put("current_routine_set_id", w.get("routine_id") == null ? null : routineSetOrder.stream().filter(i -> !done.contains(i)).findFirst().orElse(null));
        return ok(data);
    }

    private static List<String> types(Object raw) {
        if (raw == null) {
            return null;
        }
        List<String> out = new ArrayList<>();
        Matcher m = Pattern.compile("\"([A-Z_]+)\"").matcher(raw.toString());
        while (m.find()) {
            out.add(m.group(1));
        }
        return out;
    }

    // Workout::getElapsedSeconds — 멈춘 시간을 뺀 운동 시간
    private static long elapsed(Map<String, Object> w) {
        LocalDateTime paused = (LocalDateTime) w.get("paused_at");
        LocalDateTime ended = (LocalDateTime) w.get("ended_at");
        LocalDateTime until = paused != null ? paused : ended != null ? ended : LocalDateTime.now(Dates.SEOUL);
        return Math.max(0, Math.max(0, Duration.between((LocalDateTime) w.get("started_at"), until).getSeconds()) - ((Number) w.get("paused_seconds")).longValue());
    }

    private static long id(Map<String, Object> w) {
        return ((Number) w.get("id")).longValue();
    }

    private static Map<String, Object> ok(Object data) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", data);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }
}
