package kr.co.prot.api.routine;

import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import kr.co.prot.api.auth.Account;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.center.CurrentCenter;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.Paginator;
import kr.co.prot.api.common.Rules;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\RoutineController::index — 지금 센터 명부 행에 작성된, 저장한 루틴 카드 (운동 칩까지) */
@RestController
public class RoutineController {

    private final CurrentCenter currentCenter;
    private final JdbcClient jdbc;

    public RoutineController(CurrentCenter currentCenter, JdbcClient jdbc) {
        this.currentCenter = currentCenter;
        this.jdbc = jdbc;
    }

    @GetMapping("/api/routines")
    Map<String, Object> index(@RequestParam Map<String, String> params, HttpServletRequest request) {
        Rules rules = new Rules(params, Map.of("per_page", "페이지 크기")).integerBetween("per_page", 1, Integer.MAX_VALUE);
        rules.validate();
        Account user = CurrentAccount.get().orElseThrow();
        long centerId = currentCenter.idOrFail(user, request.getHeader("X-Center-Id"));
        long centerUserId = jdbc.sql("select id from center_users where center_id = :c and user_id = :u and deleted_at is null").param("c", centerId).param("u", user.id()).query(Long.class).single();
        int perPage = rules.filled("per_page") ? Integer.parseInt(rules.get("per_page")) : 10;
        int page = Paginator.pageOf(params.get("page"));
        String where = " from routines where center_user_id = :cu and is_draft = 0 and deleted_at is null";
        long total = jdbc.sql("select count(*)" + where).param("cu", centerUserId).query(Long.class).single();
        List<Map<String, Object>> rows = jdbc.sql("select *" + where + " order by created_at desc, id desc limit :limit offset :offset")
                .param("cu", centerUserId).param("limit", perPage).param("offset", (long) (page - 1) * perPage).query().listOfRows();

        Map<Long, List<Map<String, Object>>> exercises = exercises(rows.stream().map(r -> ((Number) r.get("id")).longValue()).toList());
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            long id = ((Number) r.get("id")).longValue();
            List<Map<String, Object>> list = exercises.getOrDefault(id, List.of());
            Map<String, Object> m = resource(r, list, true);
            items.add(m);
        }
        return Paginator.of(items, total, page, perPage, request.getRequestURL().toString());
    }

    /** RoutineResource. 목록 카드는 운동 수를 싣고, 운동 진행(상세)은 싣지 않는다 */
    public Map<String, Object> resource(Map<String, Object> r, List<Map<String, Object>> list, boolean withCount) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", ((Number) r.get("id")).longValue());
        m.put("center_user_id", ((Number) r.get("center_user_id")).longValue());
        m.put("trainer_id", r.get("trainer_id") == null ? null : ((Number) r.get("trainer_id")).longValue());
        m.put("title", r.get("title"));
        m.put("body_part", r.get("body_part"));
        m.put("difficulty", r.get("difficulty"));
        m.put("target_minutes", r.get("target_minutes") == null ? null : ((Number) r.get("target_minutes")).intValue());
        m.put("memo", r.get("memo"));
        m.put("repeat_weekdays", weekdays(r.get("repeat_weekdays")));
        m.put("is_start_alarm_on", asInt(r.get("is_start_alarm_on")));
        m.put("start_alarm_time", r.get("start_alarm_time"));
        m.put("is_draft", asInt(r.get("is_draft")));
        m.put("created_at", Dates.isoUtc(Dates.plain(ts(r.get("created_at")))));
        m.put("updated_at", Dates.isoUtc(Dates.plain(ts(r.get("updated_at")))));
        if (withCount) {
            m.put("routine_exercises_count", list.size());
        }
        m.put("routine_exercises", list);
        return m;
    }

    public Map<Long, List<Map<String, Object>>> exercises(List<Long> routineIds) {
        return exercises(routineIds, false);
    }

    public Map<Long, List<Map<String, Object>>> exercises(List<Long> routineIds, boolean withSets) {
        Map<Long, List<Map<String, Object>>> out = new HashMap<>();
        if (routineIds.isEmpty()) {
            return out;
        }
        List<Map<String, Object>> rows = jdbc.sql("select e.*, coalesce(e.exercise_name, x.name) x_name, x.equipment x_equipment, x.part x_part, x.`order` x_order from routine_exercises e left join exercises x on x.id = e.exercise_id where e.routine_id in (:ids) order by e.`order`, e.id")
                .param("ids", routineIds).query().listOfRows();
        for (Map<String, Object> r : rows) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", ((Number) r.get("id")).longValue());
            m.put("routine_id", ((Number) r.get("routine_id")).longValue());
            m.put("exercise_id", ((Number) r.get("exercise_id")).longValue());
            m.put("order", ((Number) r.get("order")).longValue());
            m.put("rest_seconds", r.get("rest_seconds") == null ? null : ((Number) r.get("rest_seconds")).intValue());
            m.put("tempo", r.get("tempo"));
            m.put("target_rpe", r.get("target_rpe") == null ? null : ((Number) r.get("target_rpe")).intValue());
            m.put("comment", r.get("comment"));
            if (r.get("x_name") != null) {
                Map<String, Object> x = new LinkedHashMap<>();
                x.put("id", ((Number) r.get("exercise_id")).longValue());
                x.put("name", r.get("x_name"));
                x.put("equipment", r.get("x_equipment"));
                x.put("part", r.get("x_part"));
                x.put("order", ((Number) r.get("x_order")).longValue());
                m.put("exercise", x);
            } else {
                m.put("exercise", null);
            }
            if (withSets) {
                List<Map<String, Object>> sets = new ArrayList<>();
                for (Map<String, Object> st : jdbc.sql("select * from routine_sets where routine_exercise_id = :id order by `order`, id").param("id", ((Number) r.get("id")).longValue()).query().listOfRows()) {
                    Map<String, Object> sm = new LinkedHashMap<>();
                    sm.put("id", ((Number) st.get("id")).longValue());
                    sm.put("routine_exercise_id", ((Number) st.get("routine_exercise_id")).longValue());
                    sm.put("order", ((Number) st.get("order")).longValue());
                    sm.put("type", st.get("type"));
                    sm.put("weight", ((java.math.BigDecimal) st.get("weight")).doubleValue());
                    sm.put("reps", ((Number) st.get("reps")).intValue());
                    sets.add(sm);
                }
                m.put("routine_sets", sets);
            }
            out.computeIfAbsent(((Number) r.get("routine_id")).longValue(), k -> new ArrayList<>()).add(m);
        }
        return out;
    }

    private static List<String> weekdays(Object raw) {
        List<String> out = new ArrayList<>();
        if (raw != null) {
            Matcher m = Pattern.compile("\"([A-Z]+)\"").matcher(raw.toString());
            while (m.find()) {
                out.add(m.group(1));
            }
        }
        return out;
    }

    private static Object ts(Object v) {
        return v instanceof java.sql.Timestamp t ? t.toLocalDateTime() : v;
    }

    private static int asInt(Object v) {
        return v instanceof Boolean b ? (b ? 1 : 0) : ((Number) v).intValue();
    }
}
