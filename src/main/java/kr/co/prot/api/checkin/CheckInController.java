package kr.co.prot.api.checkin;

import jakarta.servlet.http.HttpServletRequest;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import kr.co.prot.api.auth.Account;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.center.CurrentCenter;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.Paginator;
import kr.co.prot.api.common.Rules;
import kr.co.prot.api.growth.GrowthController;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\CheckInController::index, reward — 회원 출석 기록(달력)과 오늘 체크인 보상 (체크인 store 는 쓰기라 PHP) */
@RestController
public class CheckInController {

    private static final List<String> WORKOUT_TYPES = List.of("LOWER", "UPPER", "SHOULDER", "CARDIO", "CORE", "STRETCHING");
    private static final Map<Integer, Integer> BONUS_XP = Map.of(2, 20, 4, 50);
    private static final Map<Integer, Integer> BONUS_POINT = Map.of(2, 200, 4, 500);
    private static final Map<String, Integer> BONUS_WEEKS = Map.of("STREAK_TWO_WEEKS", 2, "STREAK_FOUR_WEEKS", 4);
    private static final List<String> REWARD_REASONS = List.of("CHECK_IN", "STREAK_TWO_WEEKS", "STREAK_FOUR_WEEKS");

    private final CurrentCenter currentCenter;
    private final JdbcClient jdbc;

    public CheckInController(CurrentCenter currentCenter, JdbcClient jdbc) {
        this.currentCenter = currentCenter;
        this.jdbc = jdbc;
    }

    @GetMapping("/api/check-ins")
    Map<String, Object> index(@RequestParam Map<String, String> params, HttpServletRequest request) {
        Rules rules = new Rules(params, Map.of("per_page", "페이지 크기", "month", "month")).dateYm("month").integerBetween("per_page", 1, Integer.MAX_VALUE);
        rules.validate();
        Account user = CurrentAccount.get().orElseThrow();
        long centerId = currentCenter.idOrFail(user, request.getHeader("X-Center-Id"));
        long centerUserId = jdbc.sql("select id from center_users where center_id = :c and user_id = :u and deleted_at is null").param("c", centerId).param("u", user.id()).query(Long.class).single();

        StringBuilder where = new StringBuilder(" from check_ins where center_user_id = :cu");
        Map<String, Object> bind = new HashMap<>();
        bind.put("cu", centerUserId);
        if (rules.filled("month")) {
            YearMonth month = YearMonth.parse(rules.get("month"));
            where.append(" and checked_in_on between :from and :to");
            bind.put("from", month.atDay(1));
            bind.put("to", month.atEndOfMonth());
        }
        int perPage = rules.filled("per_page") ? Integer.parseInt(rules.get("per_page")) : 10;
        int page = Paginator.pageOf(params.get("page"));
        long total = jdbc.sql("select count(*)" + where).params(bind).query(Long.class).single();
        List<Map<String, Object>> rows = jdbc.sql("select *" + where + " order by checked_in_at desc, id desc limit :limit offset :offset")
                .params(bind).param("limit", perPage).param("offset", (long) (page - 1) * perPage).query().listOfRows();

        List<Long> ids = rows.stream().map(r -> ((Number) r.get("id")).longValue()).toList();
        Map<Long, List<Map<String, Object>>> xp = byCheckIn("xp_histories", ids);
        Map<Long, List<Map<String, Object>>> points = byCheckIn("point_histories", ids);
        Map<Long, List<Map<String, Object>>> workouts = dayWorkouts(rows, centerUserId);
        LocalDateTime now = LocalDateTime.now(Dates.SEOUL);
        Map<Long, Map<String, Object>> details = workoutDetails(workouts.values().stream().flatMap(List::stream).toList());

        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            long id = ((Number) r.get("id")).longValue();
            LocalDateTime in = (LocalDateTime) r.get("checked_in_at");
            LocalDateTime out = (LocalDateTime) r.get("checked_out_at");
            boolean auto = asInt(r.get("is_auto_checked_out")) == 1;
            List<Map<String, Object>> day = workouts.getOrDefault(id, List.of());
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("center_user_id", centerUserId);
            m.put("method", r.get("method"));
            m.put("checked_in_on", Dates.plain(r.get("checked_in_on")));
            m.put("checked_in_at", Dates.plain(in));
            m.put("checked_out_at", Dates.plain(out));
            m.put("is_auto_checked_out", asInt(r.get("is_auto_checked_out")));
            m.put("duration_minutes", out == null || auto ? null : Duration.between(in, out).abs().toMinutes());
            m.put("workout_types", workoutTypes(day));
            m.put("workout_seconds", day.isEmpty() ? null : day.stream().mapToLong(w -> elapsed(w, now)).sum());
            // 출석 상세: 그날 끝낸 운동마다 루틴 이름과 한 운동 목록
            List<Map<String, Object>> dayDetails = day.stream().map(w -> details.get(((Number) w.get("id")).longValue())).toList();
            m.put("routine_title", dayDetails.isEmpty() ? null : dayDetails.get(0).get("routine_title"));
            m.put("workouts", dayDetails);
            List<Map<String, Object>> xpRows = xp.getOrDefault(id, List.of());
            m.put("reward_xp", xpRows.stream().mapToLong(x -> ((Number) x.get("xp")).longValue()).sum());
            m.put("reward_point", points.getOrDefault(id, List.of()).stream().mapToLong(x -> ((Number) x.get("point")).longValue()).sum());
            m.put("bonus_weeks", xpRows.stream().map(x -> BONUS_WEEKS.get((String) x.get("reason"))).filter(w -> w != null).findFirst().orElse(null));
            items.add(m);
        }
        return Paginator.of(items, total, page, perPage, request.getRequestURL().toString());
    }

    @GetMapping("/api/check-ins/reward")
    Map<String, Object> reward(HttpServletRequest request) {
        Account user = CurrentAccount.get().orElseThrow();
        long centerId = currentCenter.idOrFail(user, request.getHeader("X-Center-Id"));
        LocalDate today = LocalDate.now(Dates.SEOUL);
        LocalDate monday = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
        boolean pointEnabled = jdbc.sql("select is_point_enabled from centers where id = :c").param("c", centerId).query(Integer.class).single() == 1;

        TreeSet<LocalDate> dates = GrowthController.attendanceDates(jdbc, user.id(), centerId, today);
        int[] streak = GrowthController.countStreak(dates, today);
        int xp = jdbc.sql("select xp from users where id = :u").param("u", user.id()).query(Integer.class).single();
        boolean achieved = streak[1] >= 3;
        int progress = achieved && streak[0] == 4 ? 0 : streak[0];
        Integer nextWeeks = progress < 2 ? Integer.valueOf(2) : progress < 4 ? Integer.valueOf(4) : null;

        List<Map<String, Object>> xpToday = xpHistories(user.id(), today, today, REWARD_REASONS);
        List<Map<String, Object>> pointToday = pointHistories(user.id(), centerId, today, today);
        Map<String, Object> todayReward = null;
        if (xpToday.stream().anyMatch(x -> "CHECK_IN".equals(x.get("reason")))) {
            todayReward = new LinkedHashMap<>();
            todayReward.put("check_in_xp", sum(xpToday, "xp", true));
            todayReward.put("check_in_point", sum(pointToday, "point", true));
            todayReward.put("bonus_weeks", bonusWeeks(xpToday));
            todayReward.put("bonus_xp", sum(xpToday, "xp", false));
            todayReward.put("bonus_point", sum(pointToday, "point", false));
        }
        List<Map<String, Object>> xpWeek = xpHistories(user.id(), monday, today, List.of("STREAK_TWO_WEEKS", "STREAK_FOUR_WEEKS"));
        Integer weekBonus = bonusWeeks(xpWeek);
        Map<String, Object> thisWeekBonus = null;
        if (weekBonus != null) {
            thisWeekBonus = new LinkedHashMap<>();
            thisWeekBonus.put("weeks", weekBonus);
            thisWeekBonus.put("xp", xpWeek.stream().mapToLong(x -> ((Number) x.get("xp")).longValue()).sum());
            thisWeekBonus.put("point", sum(pointHistories(user.id(), centerId, monday, today), "point", false));
        }
        long balance = jdbc.sql("select coalesce(sum(remaining_point), 0) from point_histories where user_id = :u and center_id = :c and point > 0 and remaining_point > 0 and expires_on > :today")
                .param("u", user.id()).param("c", centerId).param("today", today).query(Long.class).single();

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("xp", xp);
        data.put("this_week_attendance_count", streak[1]);
        data.put("is_this_week_achieved", achieved ? 1 : 0);
        data.put("streak_weeks", streak[0]);
        data.put("today_reward", todayReward);
        data.put("this_week_bonus", thisWeekBonus);
        data.put("next_bonus_weeks", nextWeeks);
        data.put("next_bonus_progress_weeks", progress);
        data.put("next_bonus_xp", nextWeeks == null ? null : BONUS_XP.get(nextWeeks));
        data.put("next_bonus_point", pointEnabled && nextWeeks != null ? BONUS_POINT.get(nextWeeks) : 0);
        data.put("is_point_enabled", pointEnabled ? 1 : 0);
        data.put("point_balance", balance);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", data);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }

    private List<Map<String, Object>> xpHistories(long userId, LocalDate from, LocalDate to, List<String> reasons) {
        return jdbc.sql("select * from xp_histories where user_id = :u and earned_on between :f and :t and reason in (:r) order by id")
                .param("u", userId).param("f", from).param("t", to).param("r", reasons).query().listOfRows();
    }

    private List<Map<String, Object>> pointHistories(long userId, long centerId, LocalDate from, LocalDate to) {
        return jdbc.sql("select * from point_histories where user_id = :u and center_id = :c and reason in (:r) and created_at >= :f and created_at <= :t order by id")
                .param("u", userId).param("c", centerId).param("r", REWARD_REASONS).param("f", from.atStartOfDay()).param("t", to.atTime(23, 59, 59)).query().listOfRows();
    }

    private static long sum(List<Map<String, Object>> rows, String column, boolean checkIn) {
        return rows.stream().filter(r -> "CHECK_IN".equals(r.get("reason")) == checkIn).mapToLong(r -> ((Number) r.get(column)).longValue()).sum();
    }

    private static Integer bonusWeeks(List<Map<String, Object>> xpRows) {
        return xpRows.stream().map(x -> BONUS_WEEKS.get((String) x.get("reason"))).filter(w -> w != null).findFirst().orElse(null);
    }

    private Map<Long, List<Map<String, Object>>> byCheckIn(String table, List<Long> ids) {
        Map<Long, List<Map<String, Object>>> out = new HashMap<>();
        if (ids.isEmpty()) {
            return out;
        }
        for (Map<String, Object> r : jdbc.sql("select * from " + table + " where check_in_id in (:ids) order by id").param("ids", ids).query().listOfRows()) {
            out.computeIfAbsent(((Number) r.get("check_in_id")).longValue(), k -> new ArrayList<>()).add(r);
        }
        return out;
    }

    // CheckIn::loadDayWorkouts — 그날 끝낸 운동 (시작 날짜가 체크인 날짜와 같은 것)
    private Map<Long, List<Map<String, Object>>> dayWorkouts(List<Map<String, Object>> checkIns, long centerUserId) {
        Map<Long, List<Map<String, Object>>> out = new HashMap<>();
        if (checkIns.isEmpty()) {
            return out;
        }
        LocalDate min = checkIns.stream().map(r -> LocalDate.parse(Dates.plain(r.get("checked_in_on")))).min(LocalDate::compareTo).get();
        LocalDate max = checkIns.stream().map(r -> LocalDate.parse(Dates.plain(r.get("checked_in_on")))).max(LocalDate::compareTo).get();
        List<Map<String, Object>> workouts = jdbc.sql("select * from workouts where center_user_id = :cu and ended_at is not null and started_at between :f and :t order by started_at, id")
                .param("cu", centerUserId).param("f", min.atStartOfDay()).param("t", max.atTime(23, 59, 59)).query().listOfRows();
        for (Map<String, Object> c : checkIns) {
            String day = Dates.plain(c.get("checked_in_on"));
            out.put(((Number) c.get("id")).longValue(), workouts.stream().filter(w -> Dates.plain(w.get("started_at")).startsWith(day)).toList());
        }
        return out;
    }

    /** 운동마다 루틴 이름과 운동 목록 (운동 종류별 세트 수, 반복 합, 가장 무거운 무게) */
    private Map<Long, Map<String, Object>> workoutDetails(List<Map<String, Object>> workouts) {
        Map<Long, Map<String, Object>> out = new HashMap<>();
        if (workouts.isEmpty()) {
            return out;
        }
        List<Long> ids = workouts.stream().map(w -> ((Number) w.get("id")).longValue()).toList();
        Map<Long, String> routineTitles = new HashMap<>();
        List<Long> routineIds = workouts.stream().map(w -> w.get("routine_id")).filter(v -> v != null).map(v -> ((Number) v).longValue()).distinct().toList();
        if (!routineIds.isEmpty()) {
            for (Map<String, Object> r : jdbc.sql("select id, title from routines where id in (:ids)").param("ids", routineIds).query().listOfRows()) {
                routineTitles.put(((Number) r.get("id")).longValue(), (String) r.get("title"));
            }
        }
        Map<Long, List<Map<String, Object>>> exercises = new HashMap<>();
        for (Map<String, Object> e : jdbc.sql("""
                select ws.workout_id, ws.exercise_id, coalesce(max(ws.exercise_name), ex.name) as name, count(*) as set_count, sum(ws.reps) as total_reps, max(ws.weight) as max_weight
                from workout_sets ws join exercises ex on ex.id = ws.exercise_id where ws.workout_id in (:ids)
                group by ws.workout_id, ws.exercise_id, ex.name order by min(ws.id)""").param("ids", ids).query().listOfRows()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("exercise_id", ((Number) e.get("exercise_id")).longValue());
            m.put("name", e.get("name"));
            m.put("set_count", ((Number) e.get("set_count")).longValue());
            m.put("total_reps", ((Number) e.get("total_reps")).longValue());
            m.put("max_weight", ((Number) e.get("max_weight")).doubleValue());
            exercises.computeIfAbsent(((Number) e.get("workout_id")).longValue(), k -> new ArrayList<>()).add(m);
        }
        for (Map<String, Object> w : workouts) {
            long id = ((Number) w.get("id")).longValue();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("routine_id", w.get("routine_id") == null ? null : ((Number) w.get("routine_id")).longValue());
            m.put("routine_title", w.get("routine_id") == null ? null : routineTitles.get(((Number) w.get("routine_id")).longValue()));
            m.put("started_at", Dates.plain(w.get("started_at")));
            m.put("ended_at", Dates.plain(w.get("ended_at")));
            m.put("exercises", exercises.getOrDefault(id, List.of()));
            out.put(id, m);
        }
        return out;
    }

    private static List<String> workoutTypes(List<Map<String, Object>> day) {
        java.util.Set<String> types = new java.util.HashSet<>();
        for (Map<String, Object> w : day) {
            Object raw = w.get("types");
            if (raw != null) {
                java.util.regex.Matcher m = java.util.regex.Pattern.compile("\"([A-Z_]+)\"").matcher(raw.toString());
                while (m.find()) {
                    types.add(m.group(1));
                }
            }
        }
        return WORKOUT_TYPES.stream().filter(types::contains).toList();
    }

    // Workout::getElapsedSeconds (TracksPausedTime)
    private static long elapsed(Map<String, Object> w, LocalDateTime now) {
        LocalDateTime paused = (LocalDateTime) w.get("paused_at");
        LocalDateTime ended = (LocalDateTime) w.get("ended_at");
        LocalDateTime until = paused != null ? paused : ended != null ? ended : now;
        return Math.max(0, Math.max(0, Duration.between((LocalDateTime) w.get("started_at"), until).getSeconds()) - ((Number) w.get("paused_seconds")).longValue());
    }

    private static int asInt(Object v) {
        return v instanceof Boolean b ? (b ? 1 : 0) : ((Number) v).intValue();
    }
}
