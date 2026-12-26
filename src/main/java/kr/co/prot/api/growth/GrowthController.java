package kr.co.prot.api.growth;

import jakarta.servlet.http.HttpServletRequest;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import kr.co.prot.api.auth.Account;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.common.Dates;
import org.springframework.jdbc.core.simple.JdbcClient;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.Rules;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\GrowthController::show + Services\MemberGrowth — 출석으로 쌓는 경험치와 칭호. 계정 단위라 지금 센터가 없어도 준다 (대표 칭호 변경은 쓰기라 PHP) */
@RestController
public class GrowthController {

    private static final int CHECK_IN_XP = 10;
    private static final int WEEKLY_GOAL_DAYS = 3;
    private static final Map<Integer, Integer> STREAK_BONUS_XP = Map.of(2, 20, 4, 50);
    private static final int STREAK_CYCLE_WEEKS = 4;
    private static final List<String> REWARD_REASONS = List.of("CHECK_IN", "STREAK_TWO_WEEKS", "STREAK_FOUR_WEEKS");
    private static final String ESCAPE_TITLE = "NOVICE";
    private static final String DEFAULT_REPRESENTATIVE_TITLE = "STARTER";
    // 칭호 순서와 필요한 경험치
    private static final List<Map.Entry<String, Integer>> TITLES = List.of(
            Map.entry("STARTER", 10), Map.entry("HELLINI", 30), Map.entry("NOVICE", 70), Map.entry("INTERMEDIATE", 200),
            Map.entry("ADVANCED", 500), Map.entry("MASTER", 1000), Map.entry("HELLCHANG", 2000));

    private final JdbcClient jdbc;
    private final kr.co.prot.api.center.CurrentCenter currentCenter;

    public GrowthController(JdbcClient jdbc, kr.co.prot.api.center.CurrentCenter currentCenter) {
        this.jdbc = jdbc;
        this.currentCenter = currentCenter;
    }

    @GetMapping("/api/growth")
    Map<String, Object> show(HttpServletRequest request) {
        Account account = CurrentAccount.get().orElseThrow();
        return ok(data(account.id(), currentCenter.idOrNull(account, request.getHeader("X-Center-Id"))));
    }

    private static Map<String, Object> ok(Object data) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", data);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }

    /** PHP GrowthController::updateRepresentativeTitle — 얻은 칭호만 대표로 고른다 */
    @PatchMapping("/api/growth/representative-title")
    Map<String, Object> updateRepresentativeTitle(@RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        Map<String, Object> in = body == null ? Map.of() : body;
        Rules r = Rules.ofBody(in, Map.of());
        if (in.get("representative_title") != null && !(in.get("representative_title") instanceof String)) {
            r.addError("representative_title", "representative title", ":attribute(은)는 문자열이어야 합니다.")
                    .addErrorAlso("representative_title", "representative title", "선택한 :attribute(이)가 올바르지 않습니다.");
        } else {
            r.required("representative_title").in("representative_title", TITLES.stream().map(Map.Entry::getKey).toList());
        }
        r.validate();
        long userId = CurrentAccount.get().orElseThrow().id();
        int xp = ((Number) jdbc.sql("select xp from users where id = :id").param("id", userId).query().listOfRows().get(0).get("xp")).intValue();
        String title = r.get("representative_title");
        if (xp < threshold(title)) {
            throw new FailedException("아직 얻지 않은 칭호입니다.");
        }
        jdbc.sql("update users set updated_at = if(representative_title <=> :t, updated_at, :now), representative_title = :t where id = :id")
                .param("t", title).param("now", java.time.LocalDateTime.now(Dates.SEOUL)).param("id", userId).update();
        return ok(data(userId, currentCenter.idOrNull(CurrentAccount.get().orElseThrow(), request.getHeader("X-Center-Id"))));
    }

    private Map<String, Object> data(long userId, Long centerId) {
        LocalDate today = LocalDate.now(Dates.SEOUL);
        Map<String, Object> user = jdbc.sql("select xp, representative_title from users where id = :id").param("id", userId).query().listOfRows().get(0);
        int xp = ((Number) user.get("xp")).intValue();

        // MemberGrowth::of — 이어진 모든 명부 행(지운 것 포함)의 체크인 날짜
        TreeSet<LocalDate> dates = attendanceDates(jdbc, userId, centerId, today);
        int[] streak = countStreak(dates, today);

        List<Map<String, Object>> todayRows = jdbc.sql("select reason, xp from xp_histories where user_id = :u and earned_on = :d and reason in (:r)")
                .param("u", userId).param("d", today).param("r", REWARD_REASONS).query().listOfRows();
        boolean checkedInToday = todayRows.stream().anyMatch(r -> "CHECK_IN".equals(r.get("reason")));
        Integer todayXp = checkedInToday ? todayRows.stream().mapToInt(r -> ((Number) r.get("xp")).intValue()).sum() : null;

        String title = findTitle(xp);
        String nextTitle = findNextTitle(xp);
        String goalTitle = xp < threshold(ESCAPE_TITLE) ? ESCAPE_TITLE : nextTitle;
        String chosen = (String) user.get("representative_title");
        String representative = chosen != null && threshold(chosen) != null && xp >= threshold(chosen) ? chosen
                : xp >= threshold(DEFAULT_REPRESENTATIVE_TITLE) ? DEFAULT_REPRESENTATIVE_TITLE : null;
        String newTitle = todayXp == null ? null : (title == null ? findTitle(xp - todayXp) != null : !title.equals(findTitle(xp - todayXp))) ? title : null;

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("xp", xp);
        data.put("attendance_count", dates.size());
        data.put("this_week_attendance_count", streak[1]);
        data.put("streak_weeks", streak[0]);
        data.put("today_xp", todayXp);
        data.put("xp_title", title);
        data.put("xp_title_xp", title == null ? null : threshold(title));
        data.put("next_xp_title", nextTitle);
        data.put("next_xp_title_xp", nextTitle == null ? null : threshold(nextTitle));
        data.put("new_xp_title", newTitle);
        data.put("goal_title", goalTitle);
        data.put("remaining_check_ins", goalTitle == null ? null : (int) Math.ceil((threshold(goalTitle) - xp) / (double) CHECK_IN_XP));
        data.put("earned_title_count", (int) TITLES.stream().filter(t -> t.getValue() <= xp).count());
        data.put("title_count", TITLES.size());
        data.put("representative_title", representative);
        data.put("representative_title_user_count", representative == null ? null
                : jdbc.sql("select count(*) from users where deleted_at is null and xp >= :t").param("t", threshold(representative)).query(Long.class).single());
        List<Map<String, Object>> xpTitles = new ArrayList<>();
        for (Map.Entry<String, Integer> t : TITLES) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("title", t.getKey());
            m.put("threshold", t.getValue());
            m.put("is_earned", xp >= t.getValue() ? 1 : 0);
            xpTitles.add(m);
        }
        data.put("xp_titles", xpTitles);
        return data;
    }

    /** MemberGrowth::getAttendanceDates — 지금 센터의 체크인 날짜 (그 센터의 지운 명부 행 포함, 날짜 중복 없음). 지금 센터가 없으면 비어 있다 */
    public static TreeSet<LocalDate> attendanceDates(JdbcClient jdbc, long userId, Long centerId, LocalDate today) {
        TreeSet<LocalDate> dates = new TreeSet<>();
        if (centerId == null) {
            return dates;
        }
        jdbc.sql("select distinct checked_in_on from check_ins where center_user_id in (select id from center_users where user_id = :u and center_id = :c)")
                .param("u", userId).param("c", centerId).query((rs, n) -> rs.getDate(1).toLocalDate()).list().stream().filter(d -> !d.isAfter(today)).forEach(dates::add);
        return dates;
    }

    private static Integer threshold(String title) {
        return TITLES.stream().filter(t -> t.getKey().equals(title)).map(Map.Entry::getValue).findFirst().orElse(null);
    }

    private static String findTitle(int xp) {
        String found = null;
        for (Map.Entry<String, Integer> t : TITLES) {
            if (t.getValue() <= xp) {
                found = t.getKey();
            }
        }
        return found;
    }

    private static String findNextTitle(int xp) {
        return TITLES.stream().filter(t -> t.getValue() > xp).map(Map.Entry::getKey).findFirst().orElse(null);
    }

    /** MemberGrowth::countStreak — [연속 주 수, 이번 주 출석 일수]. 한 주에 3일 이상 나오면 한 주 달성, 4주를 채우면 한 바퀴가 끝나 0 으로 돌아간다 */
    public static int[] countStreak(TreeSet<LocalDate> dates, LocalDate today) {
        if (dates.isEmpty()) {
            return new int[]{0, 0};
        }
        LocalDate currentWeek = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
        Map<LocalDate, Integer> countByWeek = new java.util.HashMap<>();
        for (LocalDate d : dates) {
            countByWeek.merge(d.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)), 1, Integer::sum);
        }
        int streakWeeks = 0;
        boolean cycleCompletedThisWeek = false;
        for (LocalDate week = dates.first().with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)); !week.isAfter(currentWeek); week = week.plusWeeks(1)) {
            boolean isCurrentWeek = week.equals(currentWeek);
            if (countByWeek.getOrDefault(week, 0) < WEEKLY_GOAL_DAYS) {
                if (!isCurrentWeek) {
                    streakWeeks = 0;
                }
                continue;
            }
            streakWeeks++;
            if (streakWeeks == STREAK_CYCLE_WEEKS) {
                cycleCompletedThisWeek = isCurrentWeek;
                streakWeeks = 0;
            }
        }
        return new int[]{cycleCompletedThisWeek ? STREAK_CYCLE_WEEKS : streakWeeks, countByWeek.getOrDefault(currentWeek, 0)};
    }
}
