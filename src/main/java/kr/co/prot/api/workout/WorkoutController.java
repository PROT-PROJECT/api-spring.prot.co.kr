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
import kr.co.prot.api.common.Rules;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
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
    private final TransactionTemplate tx;

    public WorkoutController(CurrentCenter currentCenter, CenterService centers, RoutineController routines, JdbcClient jdbc, TransactionTemplate tx) {
        this.tx = tx;
        this.currentCenter = currentCenter;
        this.centers = centers;
        this.routines = routines;
        this.jdbc = jdbc;
    }

    // PHP CheckIn::AUTO_CHECK_OUT_HOURS
    private static final int AUTO_CHECK_OUT_HOURS = 6;
    // PHP Workout::scopeLatestInProgressToday — 오늘 시작했거나, 자정을 넘겨도 끝낼 수 있게 시작한 지 AUTO_CHECK_OUT_HOURS 가 지나지 않은 운동
    private static final String IN_PROGRESS_SQL = "select * from workouts where center_user_id = :cu and ended_at is null and (started_at between :f and :t or started_at > :since) order by started_at desc, id desc";

    // 오늘 시작해 끝낸 운동과, 자정을 넘겨 이어서 오늘 끝낸 운동
    private static final String ENDED_TODAY = "ended_at is not null and (started_at between :f and :t or (ended_at >= :f and started_at > :over))";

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
        Map<String, Object> inProgress = jdbc.sql(IN_PROGRESS_SQL + " limit 1")
                .param("cu", centerUserId).param("f", from).param("t", to).param("since", now().minusHours(AUTO_CHECK_OUT_HOURS)).query().listOfRows().stream().findFirst().orElse(null);
        Map<String, Object> ended = inProgress != null ? null : jdbc.sql("select * from workouts where center_user_id = :cu and " + ENDED_TODAY + " order by ended_at desc, id desc limit 1")
                .param("cu", centerUserId).param("f", from).param("t", to).param("over", from.minusHours(AUTO_CHECK_OUT_HOURS)).query().listOfRows().stream().findFirst().orElse(null);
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
        for (Map<String, Object> e : jdbc.sql("select id, routine_id, types, started_at from workouts where center_user_id = :cu and " + ENDED_TODAY + " order by started_at, id")
                .param("cu", centerUserId).param("f", from).param("t", to).param("over", from.minusHours(AUTO_CHECK_OUT_HOURS)).query().listOfRows()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id(e));
            m.put("routine_id", e.get("routine_id") == null ? null : ((Number) e.get("routine_id")).longValue());
            m.put("has_types", e.get("types") != null ? 1 : 0);
            m.put("started_at", Dates.plain(e.get("started_at")));
            endedWorkouts.add(m);
        }
        data.put("ended_workouts", endedWorkouts);
        // 자정을 넘겨 운동 중이면 시작한 날의 출석으로 본다. 앱이 같은 방문을 새 출석으로 또 남기지 않게 한다
        LocalDate startedOn = inProgress == null ? today : LocalDate.parse(Dates.plain(inProgress.get("started_at")).substring(0, 10));
        data.put("is_checked_in", jdbc.sql("select count(*) from check_ins where center_user_id = :cu and checked_in_on in (:d)").param("cu", centerUserId).param("d", List.of(today, startedOn)).query(Long.class).single() > 0 ? 1 : 0);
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

        return ok(progress(w));
    }

    private Map<String, Object> progress(Map<String, Object> w) {
        long wid = id(w);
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
        for (Map<String, Object> s : jdbc.sql("select ws.*, coalesce(ws.exercise_name, x.name) x_name from workout_sets ws left join exercises x on x.id = ws.exercise_id where ws.workout_id = :id order by ws.id").param("id", wid).query().listOfRows()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", ((Number) s.get("id")).longValue());
            m.put("workout_id", wid);
            Long rsId = s.get("routine_set_id") == null ? null : ((Number) s.get("routine_set_id")).longValue();
            m.put("routine_set_id", rsId);
            m.put("exercise_id", ((Number) s.get("exercise_id")).longValue());
            // 루틴에서 뺀 세트를 기록한 때의 이름으로 보여 준다
            m.put("exercise_name", s.get("x_name"));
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
        return data;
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

    // ---- 쓰기 (PHP WorkoutController, WorkoutSetController) ----

    private static final List<String> TYPES = List.of("LOWER", "UPPER", "SHOULDER", "CARDIO", "CORE", "STRETCHING");
    private static boolean isTrue(Object v) {
        return v instanceof Boolean b ? b : v != null && ((Number) v).intValue() == 1;
    }

    private static LocalDateTime now() {
        return LocalDateTime.now(Dates.SEOUL).withNano(0);
    }

    private long centerUserId(HttpServletRequest request) {
        Account user = CurrentAccount.get().orElseThrow();
        long centerId = currentCenter.idOrFail(user, request.getHeader("X-Center-Id"));
        return jdbc.sql("select id from center_users where center_id = :c and user_id = :u and deleted_at is null").param("c", centerId).param("u", user.id()).query(Long.class).single();
    }

    private Map<String, Object> workoutOrFail(String idText) {
        long wid = idText.matches("\\d{1,18}") ? Long.parseLong(idText) : -1;
        return jdbc.sql("select * from workouts where id = :id").param("id", wid).query().listOfRows().stream().findFirst()
                .orElseThrow(() -> new ModelNotFoundException("App\\Models\\Workout", idText));
    }

    private Map<String, Object> lock(long wid) {
        return jdbc.sql("select * from workouts where id = :id for update").param("id", wid).query().listOfRows().stream().findFirst()
                .orElseThrow(() -> new ModelNotFoundException("App\\Models\\Workout", String.valueOf(wid)));
    }

    /** TracksPausedTime::resume — 멈춘 시간을 더하고 멈춤을 푼다 */
    private void resume(Map<String, Object> w) {
        if (w.get("paused_at") == null) {
            return;
        }
        LocalDateTime now = now();
        long add = Math.max(0, Duration.between((LocalDateTime) w.get("paused_at"), now).getSeconds());
        jdbc.sql("update workouts set paused_at = null, paused_seconds = paused_seconds + :a, updated_at = :now where id = :id").param("a", add).param("now", now).param("id", id(w)).update();
    }

    /** Workout::end */
    private void end(Map<String, Object> w) {
        resume(w);
        LocalDateTime now = now();
        jdbc.sql("update workouts set ended_at = :now, updated_at = :now where id = :id").param("now", now).param("id", id(w)).update();
    }

    /** Workout::endIfNoRemainingSet — 트랜잭션 안에서 운동 행을 잡은 뒤 부른다 */
    public boolean endIfNoRemainingSet(Map<String, Object> w) {
        if (w.get("ended_at") != null || w.get("routine_id") == null) {
            return false;
        }
        long remaining = jdbc.sql("select count(*) from routine_sets rs join routine_exercises re on re.id = rs.routine_exercise_id where re.routine_id = :r and not exists (select 1 from workout_sets ws where ws.routine_set_id = rs.id and ws.workout_id = :w)")
                .param("r", ((Number) w.get("routine_id")).longValue()).param("w", id(w)).query(Long.class).single();
        if (remaining > 0) {
            return false;
        }
        end(w);
        return true;
    }

    /** CenterUser::checkOutAfterWorkout — 운동을 끝낸 시각을 그날 출석의 퇴장으로 남긴다 */
    private void checkOutAfterWorkout(long centerUserId, long wid) {
        // lock-order-ok: 첫 문장이 명부 행 잠금이고 출석 행은 같은 명부 행 잠금 아래에서만 바뀐다. 뒤따르는 출석 행 잠금은 잠금 읽기로 최신값을 읽는다
        tx.executeWithoutResult(status -> {
            jdbc.sql("select id from center_users where id = :id for update").param("id", centerUserId).query().listOfRows();
            Map<String, Object> w = jdbc.sql("select * from workouts where id = :id").param("id", wid).query().listOfRows().get(0);
            Map<String, Object> ci = jdbc.sql("select * from check_ins where center_user_id = :cu and checked_in_on = :d for update")
                    .param("cu", centerUserId).param("d", ((LocalDateTime) w.get("started_at")).toLocalDate()).query().listOfRows().stream().findFirst().orElse(null);
            if (ci == null) {
                return;
            }
            LocalDateTime checkedIn = (LocalDateTime) ci.get("checked_in_at");
            LocalDateTime endedAt = (LocalDateTime) w.get("ended_at");
            if (endedAt.isBefore(checkedIn) || endedAt.isAfter(checkedIn.plusHours(12))) {
                return;
            }
            LocalDateTime out = (LocalDateTime) ci.get("checked_out_at");
            boolean auto = isTrue(ci.get("is_auto_checked_out"));
            if (out != null && !(auto && !((LocalDateTime) w.get("started_at")).isAfter(out))) {
                return;
            }
            jdbc.sql("update check_ins set checked_out_at = :o, is_auto_checked_out = 0, updated_at = :now where id = :id")
                    .param("o", endedAt).param("now", now()).param("id", ((Number) ci.get("id")).longValue()).update();
        });
    }

    /** CenterUser::resumeTodayCheckIn — 퇴장 뒤 30분 안에 운동을 다시 시작하면 퇴장을 지운다 */
    private void resumeTodayCheckIn(long centerUserId) {
        Map<String, Object> ci = jdbc.sql("select * from check_ins where center_user_id = :cu and checked_in_on = :d").param("cu", centerUserId).param("d", LocalDate.now(Dates.SEOUL)).query().listOfRows().stream().findFirst().orElse(null);
        if (ci == null || ci.get("checked_out_at") == null || isTrue(ci.get("is_auto_checked_out"))) {
            return;
        }
        LocalDateTime out = (LocalDateTime) ci.get("checked_out_at");
        LocalDateTime now = now();
        if (!now.isBefore(out) && !now.isAfter(out.plusMinutes(30)) && now.isBefore(((LocalDateTime) ci.get("checked_in_at")).plusHours(6))) {
            jdbc.sql("update check_ins set checked_out_at = null, updated_at = :now where id = :id").param("now", now).param("id", ((Number) ci.get("id")).longValue()).update();
        }
    }

    @PostMapping("/api/workouts")
    Map<String, Object> start(@RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        Rules r = Rules.ofBody(body == null ? Map.of() : body, Map.of());
        r.integerBetween("routine_id", Long.MIN_VALUE, Long.MAX_VALUE);
        r.validate();
        Account user = CurrentAccount.get().orElseThrow();
        long centerId = currentCenter.idOrFail(user, request.getHeader("X-Center-Id"));
        long cuId = centerUserId(request);
        Long routineId = r.filled("routine_id") ? Long.parseLong(r.get("routine_id").replaceFirst("^\\+", "")) : null;
        if (routineId != null) {
            boolean mine = jdbc.sql("select count(*) from routines where id = :id and center_user_id = :cu and is_draft = 0 and deleted_at is null").param("id", routineId).param("cu", cuId).query(Long.class).single() > 0;
            if (!mine) {
                throw new FailedException("본인 루틴만 시작할 수 있습니다.");
            }
            if (jdbc.sql("select count(*) from routine_sets rs join routine_exercises re on re.id = rs.routine_exercise_id where re.routine_id = :id").param("id", routineId).query(Long.class).single() == 0) {
                throw new FailedException("운동이 없는 루틴입니다.");
            }
        }
        LocalDate today = LocalDate.now(Dates.SEOUL);
        // lock-order-ok: 첫 문장이 명부 행 잠금이고 출석 행, 운동 행은 같은 명부 행 잠금 아래에서만 바뀐다. 뒤따르는 운동 행 잠금은 잠금 읽기로 최신값을 읽는다
        long wid = tx.execute(status -> {
            jdbc.sql("select id from center_users where id = :id for update").param("id", cuId).query().listOfRows();
            resumeTodayCheckIn(cuId);
            List<Map<String, Object>> open = jdbc.sql(IN_PROGRESS_SQL + " for update").param("cu", cuId).param("f", today.atStartOfDay()).param("t", today.atTime(23, 59, 59))
                    .param("since", now().minusHours(AUTO_CHECK_OUT_HOURS)).query().listOfRows();
            Map<String, Object> current = open.isEmpty() ? null : open.get(0);
            if (current != null && (routineId == null || (current.get("routine_id") != null && ((Number) current.get("routine_id")).longValue() == routineId))) {
                return id(current);
            }
            if (current != null && current.get("routine_id") == null) {
                jdbc.sql("update workouts set routine_id = :r, updated_at = :now where id = :id").param("r", routineId).param("now", now()).param("id", id(current)).update();
                return id(current);
            }
            for (Map<String, Object> other : open) {
                end(other);
            }
            LocalDateTime now = now();
            org.springframework.jdbc.support.GeneratedKeyHolder keys = new org.springframework.jdbc.support.GeneratedKeyHolder();
            jdbc.sql("insert into workouts (center_id, center_user_id, routine_id, started_at, ended_at, created_at, updated_at) values (:c, :cu, :r, :now, null, :now, :now)")
                    .param("c", centerId).param("cu", cuId).param("r", routineId, java.sql.Types.BIGINT).param("now", now).update(keys);
            return keys.getKey().longValue();
        });
        return ok(progress(jdbc.sql("select * from workouts where id = :id").param("id", wid).query().listOfRows().get(0)));
    }

    private Map<String, Object> change(String idText, HttpServletRequest request, java.util.function.Function<Map<String, Object>, String> update, boolean checkOut) {
        Map<String, Object> w = workoutOrFail(idText);
        long cuId = centerUserId(request);
        if (((Number) w.get("center_user_id")).longValue() != cuId) {
            throw new FailedException("본인 운동만 바꿀 수 있습니다.");
        }
        String rejected = tx.execute(status -> {
            Map<String, Object> locked = lock(id(w));
            if (locked.get("ended_at") != null) {
                return "이미 끝난 운동입니다.";
            }
            return update.apply(locked);
        });
        if (rejected != null) {
            throw new FailedException(rejected);
        }
        if (checkOut) {
            checkOutAfterWorkout(cuId, id(w));
        }
        return ok(progress(jdbc.sql("select * from workouts where id = :id").param("id", id(w)).query().listOfRows().get(0)));
    }

    @PostMapping("/api/workouts/{workout}/pause")
    Map<String, Object> pause(@PathVariable("workout") String idText, HttpServletRequest request) {
        return change(idText, request, w -> {
            if (w.get("paused_at") != null) {
                return "이미 멈춘 운동입니다.";
            }
            jdbc.sql("update workouts set paused_at = :now, updated_at = :now where id = :id").param("now", now()).param("id", id(w)).update();
            return null;
        }, false);
    }

    @PostMapping("/api/workouts/{workout}/resume")
    Map<String, Object> resumeWorkout(@PathVariable("workout") String idText, HttpServletRequest request) {
        return change(idText, request, w -> {
            if (w.get("paused_at") == null) {
                return "멈추지 않은 운동입니다.";
            }
            resume(w);
            return null;
        }, false);
    }

    @PostMapping("/api/workouts/{workout}/end")
    Map<String, Object> endWorkout(@PathVariable("workout") String idText, HttpServletRequest request) {
        return change(idText, request, w -> {
            end(w);
            return null;
        }, true);
    }

    @PostMapping("/api/workouts/{workout}/record")
    Map<String, Object> record(@PathVariable("workout") String idText, @RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        Map<String, Object> w = workoutOrFail(idText);
        Map<String, Object> in = body == null ? Map.of() : body;
        Rules r = new Rules(new java.util.HashMap<>(), Map.of());
        Object raw = in.get("types");
        List<String> types = new ArrayList<>();
        if (raw == null) {
            r.addError("types", "types", ":attribute(을)를 입력해주세요.");
        } else if (!(raw instanceof List<?> list)) {
            r.addError("types", "types", ":attribute(은)는 배열이어야 합니다.");
        } else if (list.isEmpty()) {
            r.addError("types", "types", ":attribute(을)를 입력해주세요.");
        } else {
            if (list.size() > TYPES.size()) {
                r.addError("types", "types", ":attribute(은)는 " + TYPES.size() + "개를 초과할 수 없습니다.");
            }
            Map<String, Integer> counts = new java.util.HashMap<>();
            for (Object v : list) {
                counts.merge(String.valueOf(v), 1, Integer::sum);
            }
            for (int i = 0; i < list.size(); i++) {
                String key = "types." + i;
                Object v = list.get(i);
                String text = v == null ? null : v instanceof Boolean b ? (b ? "1" : "0") : v.toString();
                if (text == null || text.isEmpty()) {
                    r.addError(key, "types." + i, ":attribute(을)를 입력해주세요.");
                } else if (!TYPES.contains(text)) {
                    r.addError(key, "types." + i, "선택한 :attribute(이)가 올바르지 않습니다.");
                } else {
                    types.add(text);
                    if (counts.get(text) > 1) {
                        r.addError(key, "types." + i, ":attribute에 중복된 값이 있습니다.");
                    }
                }
            }
        }
        r.validate();
        long cuId = centerUserId(request);
        if (((Number) w.get("center_user_id")).longValue() != cuId) {
            throw new FailedException("본인 운동만 바꿀 수 있습니다.");
        }
        boolean ended = tx.execute(status -> {
            Map<String, Object> locked = lock(id(w));
            boolean hasEnded = locked.get("ended_at") == null;
            if (hasEnded) {
                end(locked);
            }
            String json = "[" + String.join(",", TYPES.stream().filter(types::contains).map(t -> "\"" + t + "\"").toList()) + "]";
            jdbc.sql("update workouts set updated_at = if(types <=> cast(:t as json), updated_at, :now), types = cast(:t as json) where id = :id").param("t", json).param("now", now()).param("id", id(w)).update();
            return hasEnded;
        });
        if (ended) {
            checkOutAfterWorkout(cuId, id(w));
        }
        return ok(progress(jdbc.sql("select * from workouts where id = :id").param("id", id(w)).query().listOfRows().get(0)));
    }

    /** weight(소수 한 자리, 0~999.9), reps(0~999) 검사 — 운동 세트와 수업 세트가 같이 쓴다 */
    public static void validateSet(Rules r) {
        validateSet(r, "weight", "reps");
    }

    public static void validateSet(Rules r, String weight, String reps) {
        r.required(weight);
        if (r.filled(weight)) {
            String v = r.get(weight);
            if (!v.matches("-?\\d+(\\.\\d+)?")) {
                r.addError(weight, r.name(weight), ":attribute(은)는 숫자여야 합니다.").addErrorAlso(weight, weight, ":attribute(은)는 소수점 아래 0-1자리여야 합니다.");
            } else {
                String frac = v.contains(".") ? v.substring(v.indexOf('.') + 1) : "";
                if (frac.length() > 1) {
                    r.addError(weight, r.name(weight), ":attribute(은)는 소수점 아래 0-1자리여야 합니다.");
                }
                double d = Double.parseDouble(v);
                if (d < 0) {
                    r.addErrorAlso(weight, r.name(weight), ":attribute(은)는 최소 0 이상이어야 합니다.");
                } else if (d > 999.9) {
                    r.addErrorAlso(weight, r.name(weight), ":attribute(은)는 999.9 이하여야 합니다.");
                }
            }
        }
        r.required(reps).integerBetween(reps, 0, 999);
    }

    @PostMapping("/api/workouts/{workout}/sets")
    Map<String, Object> addSet(@PathVariable("workout") String idText, @RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        Map<String, Object> w = workoutOrFail(idText);
        Map<String, Object> in = body == null ? Map.of() : body;
        Rules r = Rules.ofBody(in, Map.of());
        r.required("routine_set_id").integerBetween("routine_set_id", Long.MIN_VALUE, Long.MAX_VALUE);
        validateSet(r);
        r.validate();
        long cuId = centerUserId(request);
        if (((Number) w.get("center_user_id")).longValue() != cuId) {
            throw new FailedException("본인 운동 기록만 남길 수 있습니다.");
        }
        long routineSetId = Long.parseLong(r.get("routine_set_id").replaceFirst("^\\+", ""));
        boolean[] ended = {false};
        String rejected = tx.execute(status -> {
            Map<String, Object> locked = lock(id(w));
            if (locked.get("ended_at") != null) {
                return "이미 끝난 운동입니다.";
            }
            Map<String, Object> rs = locked.get("routine_id") == null ? null : jdbc.sql("select rs.id, re.exercise_id from routine_sets rs join routine_exercises re on re.id = rs.routine_exercise_id where rs.id = :id and re.routine_id = :r")
                    .param("id", routineSetId).param("r", ((Number) locked.get("routine_id")).longValue()).query().listOfRows().stream().findFirst().orElse(null);
            if (rs == null) {
                return "이 루틴의 세트가 아닙니다.";
            }
            if (jdbc.sql("select count(*) from workout_sets where workout_id = :w and routine_set_id = :r").param("w", id(w)).param("r", routineSetId).query(Long.class).single() > 0) {
                return "이미 완료한 세트입니다.";
            }
            resume(locked);
            LocalDateTime now = now();
            jdbc.sql("insert into workout_sets (workout_id, routine_set_id, exercise_id, exercise_name, weight, reps, created_at, updated_at) values (:w, :rs, :e, (select re.exercise_name from routine_exercises re join routine_sets s on s.routine_exercise_id = re.id where s.id = :rs), :wt, :rp, :now, :now)")
                    .param("w", id(w)).param("rs", routineSetId).param("e", ((Number) rs.get("exercise_id")).longValue()).param("wt", new java.math.BigDecimal(r.get("weight"))).param("rp", Integer.parseInt(r.get("reps").replaceFirst("^\\+", ""))).param("now", now).update();
            long remaining = jdbc.sql("select count(*) from routine_sets rs join routine_exercises re on re.id = rs.routine_exercise_id where re.routine_id = :r and not exists (select 1 from workout_sets ws where ws.routine_set_id = rs.id and ws.workout_id = :w)")
                    .param("r", ((Number) locked.get("routine_id")).longValue()).param("w", id(w)).query(Long.class).single();
            if (remaining == 0) {
                end(jdbc.sql("select * from workouts where id = :id").param("id", id(w)).query().listOfRows().get(0));
                ended[0] = true;
            }
            return null;
        });
        if (rejected != null) {
            throw new FailedException(rejected);
        }
        if (ended[0]) {
            checkOutAfterWorkout(cuId, id(w));
        }
        return ok(progress(jdbc.sql("select * from workouts where id = :id").param("id", id(w)).query().listOfRows().get(0)));
    }
}
