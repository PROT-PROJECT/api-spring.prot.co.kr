package kr.co.prot.api.trainerapp;

import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import kr.co.prot.api.auth.Account;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.ModelNotFoundException;
import kr.co.prot.api.common.Rules;
import kr.co.prot.api.routine.RoutineController;
import kr.co.prot.api.workout.WorkoutController;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\Trainer\RoutineController::store, update — 담당 회원의 일지(루틴) 저장, 임시저장, 고치기 */
@RestController
public class TrainerRoutineWriteController {

    private static final List<String> PARTS = List.of("LOWER", "UPPER", "CHEST", "BACK", "SHOULDER", "CORE", "FULL_BODY", "CARDIO");
    private static final List<String> DIFFICULTIES = List.of("BEGINNER", "NOVICE", "INTERMEDIATE", "ADVANCED");
    private static final List<String> DAYS = List.of("MON", "TUE", "WED", "THU", "FRI", "SAT", "SUN");
    private static final List<String> SET_TYPES = List.of("WARMUP", "MAIN");
    private static final String HM = "([01]\\d|2[0-3]):[0-5]\\d";

    private final JdbcClient jdbc;
    private final TrainerCenter trainerCenter;
    private final RoutineController routines;
    private final TransactionTemplate tx;
    private final WorkoutController workouts;

    public TrainerRoutineWriteController(JdbcClient jdbc, TrainerCenter trainerCenter, RoutineController routines, TransactionTemplate tx, WorkoutController workouts) {
        this.workouts = workouts;
        this.jdbc = jdbc;
        this.trainerCenter = trainerCenter;
        this.routines = routines;
        this.tx = tx;
    }

    /** 검증한 요청 값 */
    private record Parsed(Rules rules, Map<String, Object> in, boolean draft, boolean alarmOn, List<Map<String, Object>> exercises) {
    }

    private static boolean truthy(Object v) {
        if (v == null) {
            return false;
        }
        String s = v.toString().trim().toLowerCase();
        return s.equals("1") || s.equals("true") || s.equals("on") || s.equals("yes");
    }

    private static boolean isBlank(Object v) {
        return v == null || v.toString().isEmpty();
    }

    @SuppressWarnings("unchecked")
    private Parsed validate(Map<String, Object> in, boolean store, boolean update) {
        Map<String, String> attrs = new HashMap<>();
        attrs.put("title", "제목");
        Map<String, String> flat = new LinkedHashMap<>();
        for (String k : List.of("center_user_id", "is_draft", "title", "body_part", "difficulty", "target_minutes", "memo", "is_start_alarm_on", "start_alarm_time")) {
            if (in.get(k) != null && !(in.get(k) instanceof List) && !(in.get(k) instanceof Map)) {
                Object v = in.get(k);
                flat.put(k, v instanceof Boolean b ? (b ? "1" : "0") : v.toString());
            }
        }
        boolean draft = truthy(in.get("is_draft"));
        boolean alarmOn = truthy(in.get("is_start_alarm_on"));
        Map<String, Object> body = new LinkedHashMap<>(flat);
        Rules r = Rules.ofBody(body, attrs);
        // center_user_id
        if (store) {
            r.required("center_user_id").integerBetween("center_user_id", Integer.MIN_VALUE, Integer.MAX_VALUE);
        }
        r.required("is_draft").bool("is_draft");
        strictString(r, in, "title", true, 50);
        if (!draft) {
            r.required("body_part").required("difficulty").required("target_minutes");
        }
        r.in("body_part", PARTS).in("difficulty", DIFFICULTIES).integerBetween("target_minutes", 1, 999);
        strictString(r, in, "memo", false, 500);
        // 반복 요일
        List<?> days = in.get("repeat_weekdays") instanceof List<?> l ? l : null;
        if (in.get("repeat_weekdays") != null && days == null && !(in.get("repeat_weekdays") instanceof String s && s.isEmpty())) {
            r.addError("repeat_weekdays", "repeat weekdays", ":attribute(은)는 배열이어야 합니다.");
        } else if (alarmOn && (days == null || days.isEmpty())) {
            r.addError("repeat_weekdays", "repeat weekdays", ":attribute(을)를 입력해주세요.");
        }
        if (days != null) {
            Map<String, Integer> seen = new HashMap<>();
            for (Object d : days) {
                seen.merge(String.valueOf(d), 1, Integer::sum);
            }
            for (int i = 0; i < days.size(); i++) {
                String k = "repeat_weekdays." + i;
                Object d = days.get(i);
                if (d == null || d.toString().isEmpty()) {
                    r.addError(k, k, ":attribute(을)를 입력해주세요.");
                } else if (!(d instanceof String)) {
                    r.addError(k, k, ":attribute(은)는 문자열이어야 합니다.");
                    r.addErrorAlso(k, k, "선택한 :attribute(이)가 올바르지 않습니다.");
                } else {
                    if (!DAYS.contains(d)) {
                        r.addError(k, k, "선택한 :attribute(이)가 올바르지 않습니다.");
                    }
                    if (seen.get(d) > 1) {
                        r.addErrorAlso(k, k, ":attribute에 중복된 값이 있습니다.");
                    }
                }
            }
        }
        // 시작 알림 시각
        if (alarmOn) {
            r.required("start_alarm_time");
        }
        if (in.get("start_alarm_time") != null && !(in.get("start_alarm_time") instanceof String)) {
            r.addError("start_alarm_time", "start alarm time", ":attribute(은)는 문자열이어야 합니다.");
            r.addErrorAlso("start_alarm_time", "start alarm time", ":attribute 형식이 올바르지 않습니다.");
        } else if (r.filled("start_alarm_time") && !r.get("start_alarm_time").matches(HM)) {
            r.addError("start_alarm_time", "start alarm time", ":attribute 형식이 올바르지 않습니다.");
        }
        if (in.get("is_start_alarm_on") != null && !isBlank(in.get("is_start_alarm_on")) && !Set.of("1", "0", "true", "false").contains(in.get("is_start_alarm_on").toString())) {
            r.addError("is_start_alarm_on", "is start alarm on", ":attribute(은)는 참 또는 거짓이어야 합니다.");
        }
        // 운동과 세트
        Object exRaw = in.get("routine_exercises");
        List<Map<String, Object>> exercises = new ArrayList<>();
        if (update && !in.containsKey("routine_exercises")) {
            r.addError("routine_exercises", "routine exercises", ":attribute(을)를 포함해야 합니다.");
        }
        if (exRaw != null && !(exRaw instanceof List) && !(exRaw instanceof String s0 && s0.isEmpty())) {
            r.addError("routine_exercises", "routine exercises", ":attribute(은)는 배열이어야 합니다.");
        } else if (exRaw instanceof List<?> list) {
            Map<String, Integer> exIds = new HashMap<>();
            for (Object o : list) {
                Object id = o instanceof Map<?, ?> m ? m.get("id") : null;
                if (!isBlank(id)) {
                    exIds.merge(id.toString(), 1, Integer::sum);
                }
            }
            for (int i = 0; i < list.size(); i++) {
                Map<String, Object> e = list.get(i) instanceof Map<?, ?> m ? (Map<String, Object>) m : new LinkedHashMap<>();
                exercises.add(e);
                String p = "routine_exercises." + i + ".";
                if (update && !isBlank(e.get("id"))) {
                    idRule(r, p + "id", e.get("id"), exIds);
                }
                Object eid = e.get("exercise_id");
                if (isBlank(eid)) {
                    r.addError(p + "exercise_id", p + "exercise_id", ":attribute(을)를 입력해주세요.");
                } else if (!intLike(eid)) {
                    r.addError(p + "exercise_id", p + "exercise_id", ":attribute(은)는 정수여야 합니다.");
                }
                intRange(r, p + "rest_seconds", e.get("rest_seconds"), 0, 3600);
                strictStringNested(r, p + "tempo", e.get("tempo"), 30);
                intRange(r, p + "target_rpe", e.get("target_rpe"), 1, 10, true);
                strictStringNested(r, p + "comment", e.get("comment"), 300);
                Object setsRaw = e.get("routine_sets");
                if (setsRaw == null || (setsRaw instanceof List<?> sl && sl.isEmpty()) || (setsRaw instanceof String ss && ss.isEmpty())) {
                    r.addError(p + "routine_sets", p + "routine_sets", ":attribute(을)를 입력해주세요.");
                } else if (!(setsRaw instanceof List<?> sets)) {
                    r.addError(p + "routine_sets", p + "routine_sets", ":attribute(은)는 배열이어야 합니다.");
                } else {
                    Map<String, Integer> setIds = new HashMap<>();
                    for (Object so : sets) {
                        Object sid = so instanceof Map<?, ?> m ? m.get("id") : null;
                        if (!isBlank(sid)) {
                            setIds.merge(sid.toString(), 1, Integer::sum);
                        }
                    }
                    for (int j = 0; j < sets.size(); j++) {
                        Map<?, ?> st = sets.get(j) instanceof Map<?, ?> m ? m : Map.of();
                        String q = p + "routine_sets." + j + ".";
                        if (update && !isBlank(st.get("id"))) {
                            idRule(r, q + "id", st.get("id"), setIds);
                        }
                        Object type = st.get("type");
                        if (isBlank(type)) {
                            r.addError(q + "type", q + "type", ":attribute(을)를 입력해주세요.");
                        } else if (!SET_TYPES.contains(String.valueOf(type))) {
                            r.addError(q + "type", q + "type", "선택한 :attribute(이)가 올바르지 않습니다.");
                        }
                        Map<String, Object> sf = new LinkedHashMap<>();
                        if (!isBlank(st.get("weight"))) {
                            sf.put(q + "weight", st.get("weight"));
                        }
                        if (!isBlank(st.get("reps"))) {
                            sf.put(q + "reps", st.get("reps"));
                        }
                        Rules sr = Rules.ofBody(sf, Map.of(q + "weight", q + "weight", q + "reps", q + "reps"));
                        WorkoutController.validateSet(sr, q + "weight", q + "reps");
                        r.merge(sr);
                    }
                }
            }
        }
        return new Parsed(r, in, draft, alarmOn, exercises);
    }

    private static boolean intLike(Object v) {
        return v instanceof Integer || v instanceof Long || (v instanceof String s && s.matches("[+-]?\\d+"));
    }

    private static void idRule(Rules r, String key, Object v, Map<String, Integer> seen) {
        if (!intLike(v)) {
            r.addError(key, key, ":attribute(은)는 정수여야 합니다.");
        } else if (seen.get(v.toString()) > 1) {
            r.addError(key, key, ":attribute에 중복된 값이 있습니다.");
        }
    }

    private static void intRange(Rules r, String key, Object v, long min, long max) {
        intRange(r, key, v, min, max, false);
    }

    private static void intRange(Rules r, String key, Object v, long min, long max, boolean between) {
        if (isBlank(v)) {
            return;
        }
        if (!intLike(v)) {
            r.addError(key, key, ":attribute(은)는 정수여야 합니다.");
            return;
        }
        long n = Long.parseLong(v.toString().replaceFirst("^\\+", ""));
        if (between && (n < min || n > max)) {
            r.addError(key, key, ":attribute(은)는 " + min + "에서 " + max + " 사이여야 합니다.");
        } else if (n < min) {
            r.addError(key, key, ":attribute(은)는 최소 " + min + " 이상이어야 합니다.");
        } else if (n > max) {
            r.addError(key, key, ":attribute(은)는 " + max + " 이하여야 합니다.");
        }
    }

    private static void strictStringNested(Rules r, String key, Object v, int max) {
        if (v == null || (v instanceof String s && s.isEmpty())) {
            return;
        }
        if (!(v instanceof String s)) {
            r.addError(key, key, ":attribute(은)는 문자열이어야 합니다.");
        } else if (s.codePointCount(0, s.length()) > max) {
            r.addError(key, key, ":attribute(은)는 " + max + "자를 초과할 수 없습니다.");
        }
    }

    private static void strictString(Rules r, Map<String, Object> in, String key, boolean required, int max) {
        Object v = in.get(key);
        String label = r.name(key);
        if (v == null || (v instanceof String s0 && s0.trim().isEmpty())) {
            if (required) {
                r.addError(key, label, ":attribute(을)를 입력해주세요.");
            }
        } else if (!(v instanceof String s)) {
            r.addError(key, label, ":attribute(은)는 문자열이어야 합니다.");
        } else if (s.trim().codePointCount(0, s.trim().length()) > max) {
            r.addError(key, label, ":attribute(은)는 " + max + "자를 초과할 수 없습니다.");
        }
    }

    private Map<String, Object> ok(long routineId) {
        Map<String, Object> r = jdbc.sql("select * from routines where id = :id").param("id", routineId).query().listOfRows().get(0);
        List<Map<String, Object>> list = routines.exercises(List.of(routineId), true).getOrDefault(routineId, List.of());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", routines.resource(r, list, true));
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }

    private void requireManaged(long trainerId, long centerId, long centerUserId) {
        boolean ok = jdbc.sql("select count(*) from center_users cu where cu.id = :cu and cu.center_id = :c and cu.deleted_at is null and exists (select 1 from trainer_users tu where tu.center_user_id = cu.id and tu.trainer_id = :t)")
                .param("cu", centerUserId).param("c", centerId).param("t", trainerId).query(Long.class).single() > 0;
        if (!ok) {
            throw new FailedException("담당 회원이 아닙니다.");
        }
        // 다른 트레이너가 넘겨받은 회원의 일지는 보기만 한다
        boolean handedOver = jdbc.sql("select" + AssignedTrainers.HANDED_OVER)
                .param("cu", centerUserId).param("t", trainerId).param("today", java.time.LocalDate.now(Dates.SEOUL)).query(Boolean.class).single();
        if (handedOver) {
            throw new FailedException("담당이 끝난 회원의 일지는 저장할 수 없습니다.");
        }
    }

    private boolean allExist(List<Map<String, Object>> exercises) {
        Set<Long> ids = new java.util.LinkedHashSet<>();
        for (Map<String, Object> e : exercises) {
            ids.add(Long.parseLong(e.get("exercise_id").toString().replaceFirst("^\\+", "")));
        }
        if (ids.isEmpty()) {
            return true;
        }
        return jdbc.sql("select count(*) from exercises where id in (:ids) and deleted_at is null").param("ids", ids).query(Long.class).single() == ids.size();
    }

    private Object[] routineValues(Parsed p) {
        Map<String, Object> in = p.in();
        Object days = in.get("repeat_weekdays") instanceof List<?> l && !l.isEmpty() ? toJson(l) : null;
        return new Object[] {
            ((String) in.get("title")).trim(),
            isBlank(in.get("body_part")) ? null : in.get("body_part").toString(),
            isBlank(in.get("difficulty")) ? null : in.get("difficulty").toString(),
            isBlank(in.get("target_minutes")) ? null : Long.parseLong(in.get("target_minutes").toString().replaceFirst("^\\+", "")),
            isBlank(in.get("memo")) ? null : ((String) in.get("memo")).trim(),
            days,
            p.alarmOn() ? 1 : 0,
            isBlank(in.get("start_alarm_time")) ? null : in.get("start_alarm_time").toString(),
            p.draft() ? 1 : 0};
    }

    private static String toJson(List<?> l) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < l.size(); i++) {
            sb.append(i == 0 ? "" : ",").append('"').append(l.get(i)).append('"');
        }
        return sb.append(']').toString();
    }

    @PostMapping("/api/trainer/routines")
    Map<String, Object> store(@RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        Map<String, Object> in = body == null ? Map.of() : body;
        Parsed p = validate(in, true, false);
        p.rules().validate();
        Account trainer = CurrentAccount.get().orElseThrow();
        long centerId = trainerCenter.currentOrFail(trainer, request.getHeader("X-Center-Id"));
        long centerUserId = Long.parseLong(p.rules().get("center_user_id").replaceFirst("^\\+", ""));
        requireManaged(trainer.id(), centerId, centerUserId);
        if (!allExist(p.exercises())) {
            throw new FailedException("없는 운동입니다.");
        }
        long id = tx.execute(st -> {
            jdbc.sql("select id from trainers where id = :id lock in share mode").param("id", trainer.id()).query().listOfRows();
            Map<String, Object> cu = jdbc.sql("select * from center_users where id = :id for update").param("id", centerUserId).query().listOfRows().get(0);
            LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
            Object[] v = routineValues(p);
            GeneratedKeyHolder keys = new GeneratedKeyHolder();
            jdbc.sql("insert into routines (center_id, center_user_id, trainer_id, title, body_part, difficulty, target_minutes, memo, repeat_weekdays, is_start_alarm_on, start_alarm_time, is_draft, created_at, updated_at) values (:c, :cu, :t, :title, :bp, :df, :tm, :memo, cast(:days as json), :alarm, :at, :draft, :now, :now)")
                    .param("c", ((Number) cu.get("center_id")).longValue()).param("cu", centerUserId).param("t", trainer.id()).param("title", v[0]).param("bp", v[1], java.sql.Types.VARCHAR)
                    .param("df", v[2], java.sql.Types.VARCHAR).param("tm", v[3], java.sql.Types.INTEGER).param("memo", v[4], java.sql.Types.VARCHAR).param("days", v[5], java.sql.Types.VARCHAR)
                    .param("alarm", v[6]).param("at", v[7], java.sql.Types.VARCHAR).param("draft", v[8]).param("now", now).update(keys);
            long routineId = keys.getKey().longValue();
            sync(routineId, p.exercises(), now);
            return routineId;
        });
        return ok(id);
    }

    @PatchMapping("/api/trainer/routines/{id}")
    Map<String, Object> update(@PathVariable String id, @RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        long routineId = id.matches("\\d{1,18}") ? Long.parseLong(id) : -1;
        List<Map<String, Object>> found = jdbc.sql("select * from routines where id = :id and deleted_at is null").param("id", routineId).query().listOfRows();
        if (found.isEmpty()) {
            throw new ModelNotFoundException("App\\Models\\Routine", id);
        }
        Map<String, Object> in = body == null ? Map.of() : body;
        Parsed p = validate(in, false, true);
        p.rules().validate();
        Account trainer = CurrentAccount.get().orElseThrow();
        if (((Number) found.get(0).get("trainer_id")).longValue() != trainer.id()) {
            throw new FailedException("본인이 작성한 일지만 수정할 수 있습니다.");
        }
        long centerId = trainerCenter.currentOrFail(trainer, request.getHeader("X-Center-Id"));
        requireManaged(trainer.id(), centerId, ((Number) found.get(0).get("center_user_id")).longValue());
        // lock-order-ok: 첫 문장이 루틴 행 잠금이고 그 루틴의 운동, 세트는 그 잠금 아래에서만 바뀐다. 뒤따르는 운동 기록, 수업 잠금은 잠금 읽기다
        String rejected = tx.execute(st -> {
            Map<String, Object> routine = jdbc.sql("select * from routines where id = :id for update").param("id", routineId).query().listOfRows().get(0);
            boolean wasDraft = routine.get("is_draft") instanceof Boolean b ? b : ((Number) routine.get("is_draft")).intValue() == 1;
            if (!wasDraft && p.draft()) {
                return "이미 저장한 일지는 임시저장할 수 없습니다.";
            }
            Map<Long, List<Long>> saved = new LinkedHashMap<>();
            for (Map<String, Object> e : jdbc.sql("select id from routine_exercises where routine_id = :r").param("r", routineId).query().listOfRows()) {
                long eid = ((Number) e.get("id")).longValue();
                saved.put(eid, jdbc.sql("select id from routine_sets where routine_exercise_id = :e").param("e", eid).query(Long.class).list());
            }
            for (Map<String, Object> e : p.exercises()) {
                boolean hasId = !isBlank(e.get("id"));
                if (hasId && !saved.containsKey(Long.parseLong(e.get("id").toString().replaceFirst("^\\+", "")))) {
                    return "이 일지의 운동이 아닙니다.";
                }
                List<Long> savedSets = hasId ? saved.get(Long.parseLong(e.get("id").toString().replaceFirst("^\\+", ""))) : List.of();
                for (Object so : (List<?>) e.get("routine_sets")) {
                    Object sid = ((Map<?, ?>) so).get("id");
                    if (!isBlank(sid) && !savedSets.contains(Long.parseLong(sid.toString().replaceFirst("^\\+", "")))) {
                        return "이 일지의 세트가 아닙니다.";
                    }
                }
            }
            List<Map<String, Object>> changed = new ArrayList<>();
            for (Map<String, Object> e : p.exercises()) {
                long exId = Long.parseLong(e.get("exercise_id").toString().replaceFirst("^\\+", ""));
                if (isBlank(e.get("id"))) {
                    changed.add(e);
                } else {
                    Number savedEx = jdbc.sql("select exercise_id from routine_exercises where id = :id").param("id", Long.parseLong(e.get("id").toString().replaceFirst("^\\+", ""))).query(Long.class).single();
                    if (savedEx.longValue() != exId) {
                        changed.add(e);
                    }
                }
            }
            if (!allExist(changed)) {
                return "없는 운동입니다.";
            }
            List<Map<String, Object>> inProgress = jdbc.sql("select * from workouts where routine_id = :r and ended_at is null for update").param("r", routineId).query().listOfRows();
            jdbc.sql("select id from lessons where id in (select lesson_id from lesson_journals where routine_id = :r) and status = 'IN_PROGRESS' for update").param("r", routineId).query().listOfRows();
            LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
            Object[] v = routineValues(p);
            jdbc.sql("update routines set updated_at = if(title <=> :title and body_part <=> :bp and difficulty <=> :df and target_minutes <=> :tm and memo <=> :memo and repeat_weekdays <=> cast(:days as json) and is_start_alarm_on <=> :alarm and start_alarm_time <=> :at and is_draft <=> :draft, updated_at, :now), title = :title, body_part = :bp, difficulty = :df, target_minutes = :tm, memo = :memo, repeat_weekdays = cast(:days as json), is_start_alarm_on = :alarm, start_alarm_time = :at, is_draft = :draft where id = :id")
                    .param("title", v[0]).param("bp", v[1], java.sql.Types.VARCHAR).param("df", v[2], java.sql.Types.VARCHAR).param("tm", v[3], java.sql.Types.INTEGER).param("memo", v[4], java.sql.Types.VARCHAR)
                    .param("days", v[5], java.sql.Types.VARCHAR).param("alarm", v[6]).param("at", v[7], java.sql.Types.VARCHAR).param("draft", v[8]).param("now", now).param("id", routineId).update();
            sync(routineId, p.exercises(), now);
            for (Map<String, Object> w : inProgress) {
                workouts.endIfNoRemainingSet(w);
            }
            return null;
        });
        if (rejected != null) {
            throw new FailedException(rejected);
        }
        return ok(routineId);
    }

    // 새로 담는 운동에 남기는 그때의 지점 이름 (안 붙였으면 null). 이미 담긴 운동의 이름은 바꾸지 않는다. %s 는 루틴 번호
    private static final String BRANCH_NAME = "(select ce.custom_name from center_exercises ce join routines r on r.center_id = ce.center_id where r.id = %s and ce.exercise_id = :x)";

    /** 보낸 대로 운동, 세트를 맞춘다 (보내지 않은 것은 지운다, 순서는 배열 순서대로 1 부터) */
    private void sync(long routineId, List<Map<String, Object>> exercises, LocalDateTime now) {
        List<Long> keepEx = new ArrayList<>();
        for (Map<String, Object> e : exercises) {
            if (!isBlank(e.get("id"))) {
                keepEx.add(Long.parseLong(e.get("id").toString().replaceFirst("^\\+", "")));
            }
        }
        if (keepEx.isEmpty()) {
            jdbc.sql("delete from routine_exercises where routine_id = :r").param("r", routineId).update();
        } else {
            jdbc.sql("delete from routine_exercises where routine_id = :r and id not in (:keep)").param("r", routineId).param("keep", keepEx).update();
        }
        int order = 1;
        for (Map<String, Object> e : exercises) {
            long exerciseId = Long.parseLong(e.get("exercise_id").toString().replaceFirst("^\\+", ""));
            Object rest = isBlank(e.get("rest_seconds")) ? null : Long.parseLong(e.get("rest_seconds").toString().replaceFirst("^\\+", ""));
            Object tempo = isBlank(e.get("tempo")) ? null : e.get("tempo").toString();
            Object rpe = isBlank(e.get("target_rpe")) ? null : Long.parseLong(e.get("target_rpe").toString().replaceFirst("^\\+", ""));
            Object comment = isBlank(e.get("comment")) ? null : e.get("comment").toString();
            long reId;
            if (!isBlank(e.get("id"))) {
                reId = Long.parseLong(e.get("id").toString().replaceFirst("^\\+", ""));
                jdbc.sql("update routine_exercises set updated_at = if(exercise_id <=> :x and `order` <=> :o and rest_seconds <=> :rs and tempo <=> :tp and target_rpe <=> :rpe and comment <=> :cm, updated_at, :now), exercise_name = if(exercise_id = :x, exercise_name, " + BRANCH_NAME.formatted("routine_exercises.routine_id") + "), exercise_id = :x, `order` = :o, rest_seconds = :rs, tempo = :tp, target_rpe = :rpe, comment = :cm where id = :id")
                        .param("x", exerciseId).param("o", order).param("rs", rest, java.sql.Types.INTEGER).param("tp", tempo, java.sql.Types.VARCHAR).param("rpe", rpe, java.sql.Types.INTEGER)
                        .param("cm", comment, java.sql.Types.VARCHAR).param("now", now).param("id", reId).update();
            } else {
                GeneratedKeyHolder keys = new GeneratedKeyHolder();
                jdbc.sql("insert into routine_exercises (routine_id, exercise_id, exercise_name, `order`, rest_seconds, tempo, target_rpe, comment, created_at, updated_at) values (:r, :x, " + BRANCH_NAME.formatted(":r") + ", :o, :rs, :tp, :rpe, :cm, :now, :now)")
                        .param("r", routineId).param("x", exerciseId).param("o", order).param("rs", rest, java.sql.Types.INTEGER).param("tp", tempo, java.sql.Types.VARCHAR).param("rpe", rpe, java.sql.Types.INTEGER)
                        .param("cm", comment, java.sql.Types.VARCHAR).param("now", now).update(keys);
                reId = keys.getKey().longValue();
            }
            order++;
            List<?> sets = (List<?>) e.get("routine_sets");
            List<Long> keepSets = new ArrayList<>();
            for (Object so : sets) {
                Object sid = ((Map<?, ?>) so).get("id");
                if (!isBlank(sid)) {
                    keepSets.add(Long.parseLong(sid.toString().replaceFirst("^\\+", "")));
                }
            }
            if (keepSets.isEmpty()) {
                jdbc.sql("delete from routine_sets where routine_exercise_id = :e").param("e", reId).update();
            } else {
                jdbc.sql("delete from routine_sets where routine_exercise_id = :e and id not in (:keep)").param("e", reId).param("keep", keepSets).update();
            }
            int setOrder = 1;
            for (Object so : sets) {
                Map<?, ?> st = (Map<?, ?>) so;
                java.math.BigDecimal weight = new java.math.BigDecimal(st.get("weight").toString());
                long reps = Long.parseLong(st.get("reps").toString().replaceFirst("^\\+", ""));
                if (!isBlank(st.get("id"))) {
                    jdbc.sql("update routine_sets set updated_at = if(`order` <=> :o and type <=> :t and weight <=> :w and reps <=> :rp, updated_at, :now), `order` = :o, type = :t, weight = :w, reps = :rp where id = :id")
                            .param("o", setOrder).param("t", st.get("type").toString()).param("w", weight).param("rp", reps).param("now", now).param("id", Long.parseLong(st.get("id").toString().replaceFirst("^\\+", ""))).update();
                } else {
                    jdbc.sql("insert into routine_sets (routine_exercise_id, `order`, type, weight, reps, created_at, updated_at) values (:e, :o, :t, :w, :rp, :now, :now)")
                            .param("e", reId).param("o", setOrder).param("t", st.get("type").toString()).param("w", weight).param("rp", reps).param("now", now).update();
                }
                setOrder++;
            }
        }
    }
}
