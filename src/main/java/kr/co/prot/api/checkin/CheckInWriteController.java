package kr.co.prot.api.checkin;

import jakarta.servlet.http.HttpServletRequest;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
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
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.Rules;
import kr.co.prot.api.growth.GrowthController;
import kr.co.prot.api.notification.Notifier;
import kr.co.prot.api.pause.MembershipPauseService;
import kr.co.prot.api.point.PointWallet;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\CheckInController::store, CenterUser::checkIn, AttendanceReward::grant — 센터 체크인(비콘, QR)과 출석 보상 */
@RestController
public class CheckInWriteController {

    private static final Map<Integer, Integer> BONUS_XP = Map.of(2, 20, 4, 50);
    private static final Map<Integer, Integer> BONUS_POINT = Map.of(2, 200, 4, 500);
    private static final Map<Integer, String> BONUS_REASON = Map.of(2, "STREAK_TWO_WEEKS", 4, "STREAK_FOUR_WEEKS");
    private static final int CHECK_IN_XP = 10;
    private static final int RETURN_ABSENT_DAYS = 14;

    private final JdbcClient jdbc;
    private final CurrentCenter currentCenter;
    private final TransactionTemplate tx;
    private final Notifier notifier;
    private final PointWallet wallet;
    private final MembershipPauseService pauseService;

    public CheckInWriteController(JdbcClient jdbc, CurrentCenter currentCenter, TransactionTemplate tx, Notifier notifier, PointWallet wallet, MembershipPauseService pauseService) {
        this.jdbc = jdbc;
        this.currentCenter = currentCenter;
        this.tx = tx;
        this.pauseService = pauseService;
        this.notifier = notifier;
        this.wallet = wallet;
    }

    private static boolean has(Map<String, Object> in, String k) {
        Object v = in.get(k);
        return v != null && !(v instanceof String s && s.isEmpty());
    }

    @PostMapping("/api/check-ins")
    Map<String, Object> store(@RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        Map<String, Object> in = body == null ? Map.of() : body;
        Map<String, Object> flat = new LinkedHashMap<>();
        for (String k : List.of("beacon_uuid", "beacon_major", "beacon_minor", "beacon_rssi", "check_in_code")) {
            if (in.get(k) != null && !(in.get(k) instanceof List) && !(in.get(k) instanceof Map)) {
                flat.put(k, in.get(k));
            }
        }
        Rules r = Rules.ofBody(flat, Map.of("beacon_uuid", "비콘 UUID", "beacon_major", "비콘 번호"));
        if (!has(in, "check_in_code") && !has(in, "beacon_uuid")) {
            r.addError("beacon_uuid", "비콘 UUID", r.name("check_in_code") + "(이)가 없을 때 :attribute(을)를 입력해주세요.");
            r.addError("check_in_code", "check in code", r.name("beacon_uuid") + "(이)가 없을 때 :attribute(을)를 입력해주세요.");
        }
        if (has(in, "beacon_uuid") && has(in, "check_in_code")) {
            r.addError("beacon_uuid", "비콘 UUID", ":attribute(이)가 있으면 " + r.name("check_in_code") + "(을)를 입력할 수 없습니다.");
        }
        for (String k : List.of("beacon_uuid", "check_in_code")) {
            if (in.get(k) != null && !(in.get(k) instanceof String) && !r.hasError(k)) {
                r.addError(k, r.name(k), ":attribute(은)는 문자열이어야 합니다.");
            }
        }
        if (in.get("check_in_code") instanceof List || in.get("check_in_code") instanceof Map) {
            r.addError("check_in_code", "check in code", ":attribute(은)는 문자열이어야 합니다.");
        }
        if (in.get("beacon_uuid") instanceof List || in.get("beacon_uuid") instanceof Map) {
            r.addError("beacon_uuid", "비콘 UUID", ":attribute(은)는 문자열이어야 합니다.");
        }
        if (in.get("check_in_code") instanceof String c && c.codePointCount(0, c.length()) > 64) {
            r.addError("check_in_code", "check in code", ":attribute(은)는 64자를 초과할 수 없습니다.");
        }
        for (Object[] f : new Object[][] {{"beacon_major", 0L, 65535L}, {"beacon_minor", 0L, 65535L}, {"beacon_rssi", -127L, -1L}}) {
            String k = (String) f[0];
            r.integerBetween(k, Long.MIN_VALUE, Long.MAX_VALUE);
            if (r.filled(k) && !r.hasError(k)) {
                long n = Long.parseLong(r.get(k).replaceFirst("^\\+", ""));
                if (n < (long) f[1] || n > (long) f[2]) {
                    r.addError(k, r.name(k), ":attribute(은)는 " + f[1] + "에서 " + f[2] + " 사이여야 합니다.");
                }
            }
        }
        r.validate();

        Account user = CurrentAccount.get().orElseThrow();
        long centerId = currentCenter.idOrFail(user, request.getHeader("X-Center-Id"));
        Map<String, Object> cu = jdbc.sql("select * from center_users where center_id = :c and user_id = :u and deleted_at is null").param("c", centerId).param("u", user.id()).query().listOfRows().get(0);
        long centerUserId = ((Number) cu.get("id")).longValue();
        Map<String, Object> center = jdbc.sql("select * from centers where id = :id").param("id", centerId).query().listOfRows().get(0);

        boolean qr = has(in, "check_in_code");
        String method = qr ? "QR" : "BEACON";
        String uuid = center.get("beacon_uuid") == null ? null : center.get("beacon_uuid").toString();
        if (qr && uuid != null) {
            throw new FailedException("이 헬스장은 앱에서 비콘으로 체크인합니다.");
        }
        if (qr && !java.security.MessageDigest.isEqual(String.valueOf(center.get("check_in_code")).getBytes(), in.get("check_in_code").toString().getBytes())) {
            throw new FailedException("지금 헬스장의 체크인 QR 코드가 아닙니다.");
        }
        if (!qr) {
            if (uuid == null) {
                throw new FailedException("지금 헬스장에 체크인 비콘이 없습니다.");
            }
            Long major = has(in, "beacon_major") ? Long.parseLong(in.get("beacon_major").toString().replaceFirst("^\\+", "")) : null;
            boolean sameUuid = in.get("beacon_uuid").toString().toUpperCase().equals(uuid.toUpperCase());
            boolean sameMajor = center.get("beacon_major") == null || (major != null && major == ((Number) center.get("beacon_major")).longValue());
            if (!sameUuid || !sameMajor) {
                throw new FailedException("지금 헬스장의 비콘이 아닙니다.");
            }
        }
        LocalDate today = LocalDate.now(Dates.SEOUL);
        // 통합 회원권의 이용 지점에서는 이 지점의 휴회가 PT 이용권만 멈췄다면 회원권(통합 회원권)은 그대로 쓸 수 있다. 회원권 휴회는 판매 지점의 것이 아래에서 막는다
        boolean usageRowInUse = jdbc.sql("select count(*) from memberships where center_user_id = :cu and deleted_at is null and refunded_at is null and bundle_id is not null and bundle_id <> id and started_on <= :t and ended_on >= :t")
                .param("cu", centerUserId).param("t", today).query(Long.class).single() > 0;
        for (Map<String, Object> paused : jdbc.sql("select items from membership_pauses where center_user_id = :cu and status = 'APPROVED' and started_on <= :t and ended_on >= :t").param("cu", centerUserId).param("t", today).query().listOfRows()) {
            boolean stopsMembership = pauseService.items(paused).stream().anyMatch(i -> "membership".equals(i.get("kind")) && i.get("new_started_on") == null);
            if (!usageRowInUse || stopsMembership) {
                throw new FailedException("휴회 중에는 체크인할 수 없어요. 휴회를 해제하면 바로 이용할 수 있어요.");
            }
        }
        // 통합 회원권: 구매한 지점에서 승인된 휴회가 이 회원권을 멈추고 있으면 이용 지점도 체크인할 수 없다 (날짜만 밀린 항목은 멈춘 것이 아니다)
        for (Map<String, Object> sold : jdbc.sql("""
                select s.id sale_id, mp.items from memberships u join memberships s on s.id = u.bundle_id and s.id <> u.id
                join membership_pauses mp on mp.center_user_id = s.center_user_id and mp.status = 'APPROVED' and mp.started_on <= :t and mp.ended_on >= :t
                where u.center_user_id = :cu and u.deleted_at is null and u.refunded_at is null""").param("cu", centerUserId).param("t", today).query().listOfRows()) {
            for (Map<String, Object> item : pauseService.items(sold)) {
                if ("membership".equals(item.get("kind")) && item.get("id") instanceof Number n && n.longValue() == ((Number) sold.get("sale_id")).longValue() && item.get("new_started_on") == null) {
                    throw new FailedException("휴회 중에는 체크인할 수 없어요. 휴회를 해제하면 바로 이용할 수 있어요.");
                }
            }
        }
        boolean alive = jdbc.sql("select count(*) from memberships where center_user_id = :cu and deleted_at is null and refunded_at is null and started_on <= :t and ended_on >= :t").param("cu", centerUserId).param("t", today).query(Long.class).single() > 0
                || jdbc.sql("select count(*) from pt_tickets p where p.center_user_id = :cu and p.deleted_at is null and p.refunded_at is null and p.started_on <= :t and p.expired_on >= :t and (select count(*) from lessons l where l.pt_ticket_id = p.id and (l.status != 'CANCELED' or l.is_late_canceled = 1)) < p.lesson_count").param("cu", centerUserId).param("t", today).query(Long.class).single() > 0;
        if (!alive) {
            throw new FailedException("등록된 회원권이 없어요");
        }
        Integer minor = has(in, "beacon_minor") && !qr ? Integer.valueOf(in.get("beacon_minor").toString().replaceFirst("^\\+", "")) : null;
        Integer rssi = has(in, "beacon_rssi") && !qr ? Integer.valueOf(in.get("beacon_rssi").toString().replaceFirst("^\\+", "")) : null;

        Map<String, Object> data = tx.execute(st -> {
            jdbc.sql("select id from users where id = :id for update").param("id", user.id()).query().listOfRows();
            jdbc.sql("select id from center_users where id = :id for update").param("id", centerUserId).query().listOfRows();
            if (jdbc.sql("select count(*) from check_ins where center_user_id = :cu and checked_in_on = :t").param("cu", centerUserId).param("t", today).query(Long.class).single() > 0) {
                return null;
            }
            LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
            GeneratedKeyHolder keys = new GeneratedKeyHolder();
            jdbc.sql("insert into check_ins (center_id, center_user_id, method, beacon_minor, beacon_rssi, checked_in_at, checked_out_at, is_auto_checked_out, checked_in_on, created_at, updated_at) values (:c, :cu, :m, :bm, :br, :now, null, 0, :t, :now, :now)")
                    .param("c", centerId).param("cu", centerUserId).param("m", method).param("bm", minor, java.sql.Types.INTEGER).param("br", rssi, java.sql.Types.INTEGER).param("now", now).param("t", today).update(keys);
            long checkInId = keys.getKey().longValue();
            List<Long> trainers = jdbc.sql("select t.id from trainers t join trainer_users tu on tu.trainer_id = t.id where tu.center_user_id = :cu and t.deleted_at is null order by t.id").param("cu", centerUserId).query(Long.class).list();
            notifier.send("trainer", trainers, "CHECK_IN", String.valueOf(cu.get("name")), "체크인했어요", "check_in", checkInId);
            Map<String, Object> reward = grant(user.id(), centerId, checkInId, today, "1".equals(String.valueOf(center.get("is_point_enabled"))) || Boolean.TRUE.equals(center.get("is_point_enabled")));

            Map<String, Object> d = new LinkedHashMap<>();
            d.put("id", checkInId);
            d.put("center_user_id", centerUserId);
            d.put("method", method);
            d.put("checked_in_on", today.toString());
            d.put("checked_in_at", Dates.plain(now));
            d.put("checked_out_at", null);
            d.put("is_auto_checked_out", 0);
            d.put("duration_minutes", null);
            d.put("reward", reward);
            return d;
        });
        if (data == null) {
            throw new FailedException("오늘은 이미 체크인했습니다.");
        }
        refreshGrowth(user.id(), today);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", true);
        out.put("data", data);
        out.put("message", "성공적으로 처리되었습니다.");
        return out;
    }

    private void refreshGrowth(long userId, LocalDate today) {
        LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
        long xp = jdbc.sql("select coalesce(sum(xp), 0) from xp_histories where user_id = :u").param("u", userId).query(Long.class).single();
        long dates = jdbc.sql("select count(distinct checked_in_on) from check_ins where center_user_id in (select id from center_users where user_id = :u) and checked_in_on <= :t").param("u", userId).param("t", today).query(Long.class).single();
        jdbc.sql("update users set updated_at = if(xp <=> :xp and attendance_count <=> :ac, updated_at, :now), xp = :xp, attendance_count = :ac where id = :u")
                .param("xp", xp).param("ac", dates).param("now", now).param("u", userId).update();
    }

    private Map<String, Object> grant(long userId, long centerId, long checkInId, LocalDate today, boolean pointEnabled) {
        long previousXp = jdbc.sql("select coalesce(sum(xp), 0) from xp_histories where user_id = :u").param("u", userId).query(Long.class).single();
        boolean rewardedToday = jdbc.sql("select count(*) from xp_histories where user_id = :u and earned_on = :t and reason = 'CHECK_IN'").param("u", userId).param("t", today).query(Long.class).single() > 0;
        TreeSet<LocalDate> dates = GrowthController.attendanceDates(jdbc, userId, centerId, today);
        List<LocalDate> allDates = jdbc.sql("select distinct checked_in_on from check_ins where center_user_id in (select id from center_users where user_id = :u) order by checked_in_on").param("u", userId).query((rs, n) -> rs.getDate(1).toLocalDate()).list();
        LocalDate previousDate = null;
        for (LocalDate d : allDates) {
            if (d.isBefore(today)) {
                previousDate = d;
            }
        }
        Integer bonusWeeks = todayBonusWeeks(dates, today);
        LocalDate monday = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
        if (bonusWeeks != null && jdbc.sql("select count(*) from xp_histories where user_id = :u and earned_on between :f and :t and reason in ('STREAK_TWO_WEEKS','STREAK_FOUR_WEEKS')").param("u", userId).param("f", monday).param("t", today).query(Long.class).single() > 0) {
            bonusWeeks = null;
        }
        int bonusXp = bonusWeeks == null ? 0 : BONUS_XP.get(bonusWeeks);
        // 출석 1회 포인트는 센터가 정한다 (center-settings: 기본 100)
        int checkInPoint = jdbc.sql("select check_in_point from centers where id = :c").param("c", centerId).query(Integer.class).optional().orElse(100);
        int checkInXp = rewardedToday ? 0 : CHECK_IN_XP;
        List<Object[]> rewards = new ArrayList<>();
        if (!rewardedToday) {
            rewards.add(new Object[] {"CHECK_IN", CHECK_IN_XP, checkInPoint});
        }
        if (bonusWeeks != null) {
            rewards.add(new Object[] {BONUS_REASON.get(bonusWeeks), bonusXp, BONUS_POINT.get(bonusWeeks)});
        }
        LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
        for (Object[] rw : rewards) {
            jdbc.sql("insert into xp_histories (user_id, reason, xp, check_in_id, earned_on, created_at, updated_at) values (:u, :r, :xp, :ci, :t, :now, :now)")
                    .param("u", userId).param("r", rw[0]).param("xp", rw[1]).param("ci", checkInId).param("t", today).param("now", now).update();
            if (pointEnabled) {
                wallet.earn(userId, centerId, (String) rw[0], (Integer) rw[2], Map.of("check_in_id", checkInId));
            }
        }
        int xp = (int) previousXp + checkInXp + bonusXp;
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("is_rewarded", checkInXp > 0 ? 1 : 0);
        m.put("check_in_xp", checkInXp);
        m.put("bonus_weeks", bonusWeeks);
        m.put("bonus_xp", bonusXp);
        m.put("is_point_enabled", pointEnabled ? 1 : 0);
        m.put("check_in_point", pointEnabled && !rewardedToday ? checkInPoint : 0);
        m.put("bonus_point", pointEnabled && bonusWeeks != null ? BONUS_POINT.get(bonusWeeks) : 0);
        m.put("point_balance", pointEnabled ? (Object) wallet.balance(userId, centerId) : null);
        m.put("previous_xp", (int) previousXp);
        m.put("xp", xp);
        m.put("is_first_check_in", !rewardedToday && previousXp == 0 ? 1 : 0);
        m.put("is_return", !rewardedToday && previousDate != null && ChronoUnit.DAYS.between(previousDate, today) - 1 >= RETURN_ABSENT_DAYS ? 1 : 0);
        String title = GrowthController.findTitle(xp);
        String oldTitle = GrowthController.findTitle((int) previousXp);
        String next = GrowthController.findNextTitle(xp);
        String goal = xp < GrowthController.threshold("NOVICE") ? "NOVICE" : next;
        m.put("new_title", java.util.Objects.equals(title, oldTitle) ? null : title);
        m.put("title", title);
        m.put("title_xp", title == null ? null : GrowthController.threshold(title));
        m.put("next_title", next);
        m.put("next_title_xp", next == null ? null : GrowthController.threshold(next));
        m.put("goal_title", goal);
        m.put("remaining_check_ins", goal == null ? null : (int) Math.ceil((GrowthController.threshold(goal) - xp) / (double) CHECK_IN_XP));
        m.put("earned_title_count", (int) GrowthController.TITLES.stream().filter(t -> t.getValue() <= xp).count());
        m.put("title_count", GrowthController.TITLES.size());
        return m;
    }

    /** MemberGrowth::countStreak 의 today_bonus_weeks — 오늘이 그 주 3번째 출석이면서 연속 주 수가 보너스 주 수일 때 */
    private static Integer todayBonusWeeks(TreeSet<LocalDate> dates, LocalDate today) {
        if (dates.isEmpty()) {
            return null;
        }
        LocalDate currentWeek = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
        Map<LocalDate, List<LocalDate>> byWeek = new HashMap<>();
        for (LocalDate d : dates) {
            byWeek.computeIfAbsent(d.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)), k -> new ArrayList<>()).add(d);
        }
        int streak = 0;
        Integer bonus = null;
        for (LocalDate week = dates.first().with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)); !week.isAfter(currentWeek); week = week.plusWeeks(1)) {
            List<LocalDate> wd = byWeek.getOrDefault(week, List.of());
            if (wd.size() < 3) {
                if (!week.equals(currentWeek)) {
                    streak = 0;
                }
                continue;
            }
            streak++;
            if (BONUS_XP.containsKey(streak) && wd.get(2).equals(today)) {
                bonus = streak;
            }
            if (streak == 4) {
                streak = 0;
            }
        }
        return bonus;
    }
}
