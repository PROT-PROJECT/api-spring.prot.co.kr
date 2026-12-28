package kr.co.prot.api.scheduler;

import java.text.NumberFormat;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import kr.co.prot.api.admin.HqNoticeController;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.notification.Notifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * PHP app/Console 의 정기 명령 (Kernel 스케줄의 시각 그대로). @Scheduled 는 prot.scheduler.enabled=true 일 때만 돈다 (SchedulerConfig).
 * withoutOverlapping 은 스케줄러 스레드가 하나라 한 서버 안에서는 겹치지 않는다. 서버를 여러 대 띄우면 한 대에서만 켠다
 */
@Component
public class ScheduledCommands {

    private static final Logger LOG = LoggerFactory.getLogger(ScheduledCommands.class);
    private static final String ZONE = "Asia/Seoul";
    private static final int REMINDER_MINUTES = 30;
    private static final int ROUTINE_CATCH_UP_MINUTES = 5;
    private static final int POINT_EXPIRE_NOTICE_DAYS = 30;
    private static final int COUPON_EXPIRE_NOTICE_DAYS = 3;
    private static final int APPROVAL_DEADLINE_MINUTES = 30;
    private static final DateTimeFormatter HM = DateTimeFormatter.ofPattern("HH:mm");

    // 이용요금 결제가 끝난 센터는 뺀다 (CenterSubscription::scopeWhereUsable). 센터가 지워졌어도 이용할 수 있는 구독이면 포함이다
    private static final String USABLE = """
            exists (select 1 from center_subscriptions s where s.center_id = %s and (
                s.is_exempt = 1 or s.status in ('ACTIVE', 'PAST_DUE')
                or (s.status = 'CANCEL_RESERVED' and s.period_ended_on >= :today)))
            """;

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final Notifier notifier;
    private final kr.co.prot.api.pause.MembershipPauseService pauses;
    private final HqNoticeController hqNotices;
    private final kr.co.prot.api.pthealth.PtHealthRecords ptHealth;

    public ScheduledCommands(JdbcClient jdbc, TransactionTemplate tx, Notifier notifier, HqNoticeController hqNotices, kr.co.prot.api.pause.MembershipPauseService pauses,
                             kr.co.prot.api.pthealth.PtHealthRecords ptHealth) {
        this.ptHealth = ptHealth;
        this.pauses = pauses;
        this.jdbc = jdbc;
        this.tx = tx;
        this.notifier = notifier;
        this.hqNotices = hqNotices;
    }

    private static LocalDateTime now() {
        return LocalDateTime.now(Dates.SEOUL).withNano(0);
    }

    private static String usable(String centerId) {
        return USABLE.formatted(centerId);
    }

    private static long id(Object v) {
        return ((Number) v).longValue();
    }

    private static Long idOrNull(Object v) {
        return v == null ? null : id(v);
    }

    // notifications.created_at 은 timestamp 라 비교를 SQL 에서 한다
    private boolean notified(String accountType, long accountId, String type, String notifiableType, long notifiableId, String createdAfterSql, Map<String, Object> bind) {
        return jdbc.sql("select count(*) from notifications n where n.account_type = :at and n.account_id = :a and n.type = :t and n.notifiable_type = :nt and n.notifiable_id = :ni" + createdAfterSql)
                .param("at", accountType).param("a", accountId).param("t", type).param("nt", notifiableType).param("ni", notifiableId).params(bind).query(Long.class).single() > 0;
    }

    /** notifications:lesson-reminders (매분) — 수업 30분 전과 수업일지 미작성 알림 */
    @Scheduled(cron = "0 * * * * *", zone = ZONE)
    public void lessonReminders() {
        sendLessonReminders();
        sendJournalMissing();
    }

    /*
     * 30분 안에 시작하는 예정 수업. 시작 30분 안에 잡히거나 옮겨진 수업(일정을 잡은 때가 시작 30분 전보다 늦음)은 "30분 전" 문구가 맞지 않아 보내지 않는다.
     * 알림을 보낸 뒤 수업을 늦추면 다시 보낸다 (이미 보냈는지는 일정을 다시 잡은 뒤에 만든 알림만 본다)
     */
    private void sendLessonReminders() {
        LocalDateTime now = now();
        List<Map<String, Object>> lessons = jdbc.sql("""
                select l.id, l.trainer_id, l.scheduled_started_at, cu.user_id, cu.name as member_name, t.name as trainer_name,
                       coalesce(l.rescheduled_at, l.created_at) as schedule_set_at
                from lessons l join center_users cu on cu.id = l.center_user_id join trainers t on t.id = l.trainer_id
                where l.status = 'SCHEDULED' and l.scheduled_started_at > :now and l.scheduled_started_at <= :until
                  and coalesce(l.rescheduled_at, l.created_at) < date_sub(l.scheduled_started_at, interval 30 minute)
                  and\s""" + usable("l.center_id") + " order by l.id")
                .param("now", now).param("until", now.plusMinutes(REMINDER_MINUTES)).param("today", now.toLocalDate()).query().listOfRows();
        for (Map<String, Object> lesson : lessons) {
            long lessonId = id(lesson.get("id"));
            LocalDateTime startedAt = ((java.sql.Timestamp) toTimestamp(lesson.get("scheduled_started_at"))).toLocalDateTime();
            Object setAt = lesson.get("schedule_set_at");
            // 0시 30분 전 수업은 다음 날 수업이다
            String message = (startedAt.toLocalDate().equals(now.toLocalDate()) ? "오늘" : "내일") + " " + startedAt.format(HM) + " PT 30분 전이에요.";
            Map<String, Object> after = Map.of("setAt", setAt);
            // 명부 user 가 빈 회원(앱 미연동)은 받는 사람이 없어 보내지 않는다. 회원과 트레이너는 id 가 겹쳐 계정 종류도 같이 본다
            if (lesson.get("user_id") != null && !notified("user", id(lesson.get("user_id")), "LESSON_REMINDER", "lesson", lessonId, " and n.created_at > :setAt", after)) {
                notifier.send("user", List.of(id(lesson.get("user_id"))), "LESSON_REMINDER", lesson.get("trainer_name") + " 트레이너", message, "lesson", lessonId);
            }
            if (!notified("trainer", id(lesson.get("trainer_id")), "LESSON_REMINDER", "lesson", lessonId, " and n.created_at > :setAt", after)) {
                notifier.send("trainer", List.of(id(lesson.get("trainer_id"))), "LESSON_REMINDER", (String) lesson.get("member_name"), message, "lesson", lessonId);
            }
        }
    }

    private static Object toTimestamp(Object v) {
        return v instanceof LocalDateTime t ? java.sql.Timestamp.valueOf(t) : v;
    }

    /* 끝난 지 24시간이 지나도 일지를 저장하지 않은 수업의 트레이너에게 한 번. 48시간 아래 경계는 처음 배포할 때 지난 수업 알림이 한꺼번에 생기지 않게 한다 */
    private void sendJournalMissing() {
        LocalDateTime now = now();
        List<Map<String, Object>> lessons = jdbc.sql("""
                select l.id, l.trainer_id from lessons l
                where l.status = 'COMPLETED' and l.ended_at <= :late and l.ended_at >= :early
                  and not exists (select 1 from lesson_journals j where j.lesson_id = l.id and j.saved_at is not null)
                  and\s""" + usable("l.center_id") + " order by l.id")
                .param("late", now.minusHours(24)).param("early", now.minusHours(48)).param("today", now.toLocalDate()).query().listOfRows();
        for (Map<String, Object> lesson : lessons) {
            long trainerId = id(lesson.get("trainer_id"));
            if (!notified("trainer", trainerId, "JOURNAL_MISSING", "lesson", id(lesson.get("id")), "", Map.of())) {
                notifier.send("trainer", List.of(trainerId), "JOURNAL_MISSING", "아직 작성하지 않은 수업 일지가 있어요!", "놓치지 말고 일지를 작성해주세요", "lesson", id(lesson.get("id")));
            }
        }
    }

    /** notifications:routine-reminders (매분) — 회원 일지의 시작 알림을 반복 요일 그 시각에 회원에게. 명령이 밀려도 5분 안은 지난 시각까지 본다 */
    @Scheduled(cron = "0 * * * * *", zone = ZONE)
    public void routineReminders() {
        LocalDateTime now = now();
        LocalDateTime from = now.minusMinutes(ROUTINE_CATCH_UP_MINUTES);
        String weekday = now.getDayOfWeek().name().substring(0, 3);
        // 자정 직후에는 앞 날 시각을 보지 않는다 (그날 0시부터)
        String catchUp = from.toLocalDate().equals(now.toLocalDate()) ? " and r.start_alarm_time > :from" : "";
        // 그 시각이 지난 뒤에 저장한 루틴(updated_at 이 그날 알림 시각보다 늦음)은 그날 보내지 않는다
        List<Map<String, Object>> routines = jdbc.sql("""
                select r.id, r.title, r.trainer_id, r.center_id, cu.id as cu_id, cu.center_id as cu_center_id, cu.deleted_at as cu_deleted_at, u.id as user_id, u.center_id as user_center_id, t.name as trainer_name
                from routines r join center_users cu on cu.id = r.center_user_id left join users u on u.id = cu.user_id join trainers t on t.id = r.trainer_id
                where r.is_draft = 0 and r.deleted_at is null and r.is_start_alarm_on = 1 and r.start_alarm_time <= :nowHm""" + catchUp + """

                  and json_contains(r.repeat_weekdays, json_quote(:wd))
                  and r.updated_at <= str_to_date(concat(:day, ' ', r.start_alarm_time), '%Y-%m-%d %H:%i')
                  and\s""" + usable("r.center_id") + " order by r.id")
                .param("nowHm", now.format(HM)).param("from", from.format(HM)).param("wd", weekday).param("day", now.toLocalDate().toString()).param("today", now.toLocalDate()).query().listOfRows();
        for (Map<String, Object> routine : routines) {
            // 회원은 지금 센터 명부의 루틴만 본다: 지워진 명부 행과 지금 센터가 바뀐 회원은 뺀다
            if (routine.get("user_id") == null || routine.get("cu_deleted_at") != null || !java.util.Objects.equals(idOrNull(routine.get("user_center_id")), idOrNull(routine.get("center_id")))) {
                continue;
            }
            long routineId = id(routine.get("id"));
            long userId = id(routine.get("user_id"));
            if (notified("user", userId, "ROUTINE_REMINDER", "routine", routineId, " and n.created_at >= :startOfDay", Map.of("startOfDay", now.toLocalDate().atStartOfDay()))) {
                continue;
            }
            // 일지를 쓴 트레이너가 그 회원의 담당이 아니게 됐거나 퇴사, 탈퇴, 정지면 알림을 끌 사람이 없어 보내지 않는다
            boolean trainerOk = jdbc.sql("""
                    select count(*) from trainers t where t.id = :t and t.deleted_at is null and t.suspended_at is null
                      and exists (select 1 from trainer_users tu where tu.trainer_id = t.id and tu.center_user_id = :cu)
                      and exists (select 1 from center_trainers ct where ct.trainer_id = t.id and ct.center_id = :c and ct.status != 'RESIGNED')""")
                    .param("t", routine.get("trainer_id")).param("cu", routine.get("cu_id")).param("c", routine.get("cu_center_id")).query(Long.class).single() > 0;
            if (!trainerOk) {
                continue;
            }
            notifier.send("user", List.of(userId), "ROUTINE_REMINDER", routine.get("trainer_name") + " 트레이너", "'" + routine.get("title") + "' 루틴을 시작할 시간이에요.", "routine", routineId);
        }
    }

    /** points:notify-expiring (매일 10:00) — 30일 안에 소멸하는 포인트가 있는 회원에게 소멸하는 달마다 한 번 */
    @Scheduled(cron = "0 0 10 * * *", zone = ZONE)
    public void notifyExpiringPoints() {
        LocalDate today = LocalDate.now(Dates.SEOUL);
        String unnotified = """
                from point_histories p join users u on u.id = p.user_id join centers c on c.id = p.center_id
                where u.deleted_at is null and c.deleted_at is null and %s
                  and exists (select 1 from center_users cu where cu.user_id = p.user_id and cu.center_id = p.center_id and cu.deleted_at is null)
                  and p.point > 0 and p.remaining_point > 0 and p.expires_on > :today and p.expire_notified_at is null
                """.formatted(usable("c.id"));
        // 소멸이 가까운 알맹이가 있는 (회원, 센터, 소멸 달). 알림에는 그 달에 소멸하는 알맹이 전부를 센다
        Map<String, Object[]> targets = new LinkedHashMap<>();
        for (Map<String, Object> r : jdbc.sql("select p.user_id, p.center_id, date_format(p.expires_on, '%Y-%m-01') as month " + unnotified + " and p.expires_on <= :until order by p.id")
                .param("today", today).param("until", today.plusDays(POINT_EXPIRE_NOTICE_DAYS)).query().listOfRows()) {
            targets.putIfAbsent(r.get("user_id") + "-" + r.get("center_id") + "-" + r.get("month"), new Object[] {id(r.get("user_id")), id(r.get("center_id")), LocalDate.parse((String) r.get("month"))});
        }
        for (Object[] target : targets.values()) {
            LocalDate month = (LocalDate) target[2];
            List<Map<String, Object>> lots = jdbc.sql("select p.id, p.remaining_point, cast(p.expires_on as char) as expires_on, c.name as center_name, c.is_point_enabled " + unnotified
                    + " and p.user_id = :u and p.center_id = :c and p.expires_on between :from and :to order by p.id")
                    .param("today", today).param("u", target[0]).param("c", target[1]).param("from", month).param("to", month.withDayOfMonth(month.lengthOfMonth())).query().listOfRows();
            if (lots.isEmpty()) {
                continue;
            }
            long sum = lots.stream().mapToLong(l -> id(l.get("remaining_point"))).sum();
            LocalDate first = LocalDate.parse(lots.stream().map(l -> (String) l.get("expires_on")).min(String::compareTo).get());
            LocalDate last = LocalDate.parse(lots.stream().map(l -> (String) l.get("expires_on")).max(String::compareTo).get());
            String firstLabel = first.getMonthValue() + "월 " + first.getDayOfMonth() + "일";
            String lastLabel = last.getMonthValue() + "월 " + last.getDayOfMonth() + "일";
            String label = firstLabel.equals(lastLabel) ? firstLabel + "에" : firstLabel + "부터 " + lastLabel + "까지 차례로";
            String guide = id(lots.get(0).get("is_point_enabled")) == 1 ? " 소멸 전에 쿠폰으로 교환해보세요." : "";
            String message = lots.get(0).get("center_name") + "에서 적립한 " + NumberFormat.getIntegerInstance(Locale.US).format(sum) + " P가 " + label + " 소멸돼요." + guide;
            List<Long> ids = lots.stream().map(l -> id(l.get("id"))).toList();
            tx.executeWithoutResult(st -> {
                jdbc.sql("update point_histories set expire_notified_at = :now, updated_at = :now where id in (:ids)").param("now", now()).param("ids", ids).update();
                notifier.send("user", List.of((Long) target[0]), "POINT_EXPIRING", "곧 소멸되는 포인트가 있어요", message, "center", (Long) target[1]);
            });
        }
    }

    /** coupons:notify-expiring (매일 10:00) — 3일 안에 만료되는 쿠폰이 있는 회원에게 같은 만료일끼리 한 번 */
    @Scheduled(cron = "0 0 10 * * *", zone = ZONE)
    public void notifyExpiringCoupons() {
        LocalDate today = LocalDate.now(Dates.SEOUL);
        Map<String, List<Map<String, Object>>> groups = new LinkedHashMap<>();
        for (Map<String, Object> c : jdbc.sql("""
                select uc.id, uc.user_id, uc.center_id, uc.name, cast(uc.valid_until as char) as valid_until, ce.name as center_name
                from user_coupons uc join users u on u.id = uc.user_id join centers ce on ce.id = uc.center_id
                where u.deleted_at is null and ce.deleted_at is null and\s""" + usable("ce.id") + """

                  and exists (select 1 from center_users cu where cu.user_id = uc.user_id and cu.center_id = uc.center_id and cu.deleted_at is null)
                  and uc.revoked_at is null and uc.used_at is null and uc.valid_until >= :today and uc.expire_notified_at is null and uc.valid_until <= :until
                order by uc.id""").param("today", today).param("until", today.plusDays(COUPON_EXPIRE_NOTICE_DAYS)).query().listOfRows()) {
            groups.computeIfAbsent(c.get("user_id") + "-" + c.get("center_id") + "-" + c.get("valid_until"), k -> new ArrayList<>()).add(c);
        }
        for (List<Map<String, Object>> coupons : groups.values()) {
            Map<String, Object> first = coupons.get(0);
            int other = coupons.size() - 1;
            String name = "'" + first.get("name") + "'" + (other > 0 ? " 외 " + other + "장" : " 쿠폰");
            LocalDate validUntil = LocalDate.parse((String) first.get("valid_until"));
            String message = first.get("center_name") + " " + name + "은 " + validUntil.getMonthValue() + "월 " + validUntil.getDayOfMonth() + "일까지 사용할 수 있어요.";
            List<Long> ids = coupons.stream().map(c -> id(c.get("id"))).toList();
            tx.executeWithoutResult(st -> {
                jdbc.sql("update user_coupons set expire_notified_at = :now, updated_at = :now where id in (:ids)").param("now", now()).param("ids", ids).update();
                notifier.send("user", List.of(id(first.get("user_id"))), "COUPON_EXPIRING", "곧 만료되는 쿠폰이 있어요", message, "center", id(first.get("center_id")));
            });
        }
    }

    /** lessons:auto-confirm (10분마다) — 회원이 기한 안에 답하지 않은 수업 확인을 자동 완료. 답하는 중인 회원과 겹치지 않게 대기인 행만 한 번에 바꾼다 */
    @Scheduled(cron = "0 */10 * * * *", zone = ZONE)
    public void autoConfirmLessons() {
        LocalDateTime now = now();
        jdbc.sql("update lessons set member_confirm_status = 'AUTO_CONFIRMED', member_confirm_resolved_at = :now, updated_at = :now where member_confirm_status = 'PENDING' and member_confirm_due_at <= :now")
                .param("now", now).update();
    }

    /** pt-bookings:close-unapproved (매분) — 수업 30분 전까지 승인하지 않은 PT 예약 신청을 끝낸다 */
    @Scheduled(cron = "0 * * * * *", zone = ZONE)
    public void closeUnapprovedBookings() {
        LocalDateTime now = now();
        // 결제 취소에 실패한 신청은 시작 시각이 지나도 하루 동안 다시 한다. 그보다 오래된 예전 신청은 건드리지 않는다
        List<Long> ids = jdbc.sql("select id from pt_bookings where status = 'PENDING' and scheduled_started_at >= :from and scheduled_started_at <= :until order by id")
                .param("from", now.minusDays(1)).param("until", now.plusMinutes(APPROVAL_DEADLINE_MINUTES)).query(Long.class).list();
        for (Long bookingId : ids) {
            try {
                tx.executeWithoutResult(st -> expire(bookingId));
            } catch (RuntimeException e) {
                // 실패한 신청은 대기로 남아 다음 실행에서 다시 한다. 나머지 신청은 계속 처리한다
                LOG.error("PT 예약 신청을 끝내지 못했습니다: id={}", bookingId, kr.co.prot.api.common.SafeLog.scrub(e));
            }
        }
    }

    // PtBooking::reject(true). 앱 결제를 취소하는 Payment::refundForBooking(토스)은 아직 Spring 에 없다
    private void expire(long bookingId) {
        Map<String, Object> b = jdbc.sql("""
                select b.id, b.status, b.scheduled_started_at, b.trainer_id, cu.user_id, cu.name as member_name, t.name as trainer_name
                from pt_bookings b join center_users cu on cu.id = b.center_user_id join trainers t on t.id = b.trainer_id where b.id = :id for update""")
                .param("id", bookingId).query().singleRow();
        // 잠금을 기다리는 사이 답했거나 회원이 시간을 뒤로 옮겼으면 끝내지 않는다
        LocalDateTime startedAt = ((java.sql.Timestamp) toTimestamp(b.get("scheduled_started_at"))).toLocalDateTime();
        if (!"PENDING".equals(b.get("status")) || startedAt.minusMinutes(APPROVAL_DEADLINE_MINUTES).isAfter(now())) {
            return;
        }
        if (jdbc.sql("select count(*) from payments where pt_booking_id = :id and status = 'PAID'").param("id", bookingId).query(Long.class).single() > 0) {
            // ponytail: 토스 결제 취소가 Spring 에 생기기 전까지 결제된 신청은 대기로 둔다 (PHP 도 취소에 실패하면 대기로 남는다). 취소를 옮기면 여기서 환불한다
            throw new IllegalStateException("결제 취소가 아직 Spring 에 없습니다");
        }
        LocalDateTime now = now();
        jdbc.sql("update pt_bookings set status = 'REJECTED', responded_at = :now, expired_at = :now, updated_at = :now where id = :id").param("now", now).param("id", bookingId).update();
        notifier.send("user", java.util.Collections.singletonList(idOrNull(b.get("user_id"))), "PT_BOOKING_REJECTED", b.get("trainer_name") + " 트레이너", "승인 마감이 지나 PT 예약 신청이 종료됐어요", "pt_booking", bookingId);
        notifier.send("trainer", List.of(id(b.get("trainer_id"))), "PT_BOOKING_CANCELED", b.get("member_name") + " 회원", "승인 마감이 지나 PT 예약 신청이 종료됐어요", "pt_booking", bookingId);
    }

    /** check-ins:close-open (10분마다) — 입장 후 6시간이 지난 출석의 퇴장을 입장 + 6시간으로 채운다 (자동 퇴장). 그사이 퇴장이 채워졌으면 덮어쓰지 않는다 */
    @Scheduled(cron = "0 */10 * * * *", zone = ZONE)
    public void closeOpenCheckIns() {
        jdbc.sql("update check_ins set checked_out_at = date_add(checked_in_at, interval 6 hour), is_auto_checked_out = 1, updated_at = :now where checked_out_at is null and checked_in_at <= :limit")
                .param("now", now()).param("limit", now().minusHours(6)).update();
    }

    /** points:expire (매일 00:10) — 소멸일이 된 포인트를 소멸 내역으로 남긴다 (PointWallet::expire) */
    @Scheduled(cron = "0 10 0 * * *", zone = ZONE)
    public void expirePoints() {
        LocalDate today = LocalDate.now(Dates.SEOUL);
        List<Map<String, Object>> owners = jdbc.sql("select distinct user_id, center_id from point_histories where point > 0 and remaining_point > 0 and expires_on <= :today")
                .param("today", today).query().listOfRows();
        for (Map<String, Object> o : owners) {
            tx.executeWithoutResult(st -> {
                jdbc.sql("select id from users where id = :u for update").param("u", o.get("user_id")).query().listOfRows();
                List<Map<String, Object>> lots = jdbc.sql("select id, remaining_point from point_histories where user_id = :u and center_id = :c and point > 0 and remaining_point > 0 and expires_on <= :today order by id for update")
                        .param("u", o.get("user_id")).param("c", o.get("center_id")).param("today", today).query().listOfRows();
                long expired = lots.stream().mapToLong(l -> id(l.get("remaining_point"))).sum();
                if (expired == 0) {
                    return;
                }
                LocalDateTime now = now();
                jdbc.sql("update point_histories set remaining_point = 0, updated_at = :now where id in (:ids)").param("now", now).param("ids", lots.stream().map(l -> id(l.get("id"))).toList()).update();
                jdbc.sql("insert into point_histories (user_id, center_id, reason, point, remaining_point, expires_on, created_at, updated_at) values (:u, :c, 'EXPIRE', :p, 0, null, :now, :now)")
                        .param("u", o.get("user_id")).param("c", o.get("center_id")).param("p", -expired).param("now", now).update();
            });
        }
    }

    /**
     * notices:push (매분) — 예약 시각이 지나 게시중이 된 글 가운데 푸시를 켜고 아직 보내지 않은 글의 게시 알림 (Notice::pushIfPublished).
     * 밤(21시 ~ 8시)의 이벤트는 보내지 않고 남겨 8시에 보낸다. 보낸 시각을 조건부로 채워 한 글에 한 번만 간다
     */
    @Scheduled(cron = "0 * * * * *", zone = ZONE)
    public void pushNotices() {
        LocalDateTime now = now();
        String waiting = " from notices n where n.deleted_at is null and n.is_push = 1 and n.pushed_at is null and n.published_at <= :now and (n.ended_on is null or n.ended_on >= :today) and "
                + usable("n.center_id");
        List<Long> ids = jdbc.sql("select n.id" + waiting + " order by n.published_at, n.id").param("now", now).param("today", now.toLocalDate()).query(Long.class).list();
        boolean quiet = now.getHour() >= 21 || now.getHour() < 8;
        for (Long noticeId : ids) {
            tx.executeWithoutResult(st -> {
                // 읽은 뒤 바뀐 글은 DB 의 지금 값으로 다시 걸러 조건부로 보낸 시각을 채운다
                int claimed = jdbc.sql("update notices n set n.pushed_at = :now, n.updated_at = :now where n.id = :id" + waiting.replace(" from notices n where", " and") + (quiet ? " and n.type != 'EVENT'" : ""))
                        .param("now", now).param("id", noticeId).param("today", now.toLocalDate()).update();
                if (claimed == 0) {
                    return;
                }
                Map<String, Object> n = jdbc.sql("select id, center_id, type, title, audiences from notices where id = :id").param("id", noticeId).query().singleRow();
                boolean event = "EVENT".equals(n.get("type"));
                String audiences = n.get("audiences") == null ? "[]" : n.get("audiences").toString();
                long centerId = id(n.get("center_id"));
                String type = event ? "EVENT_PUBLISHED" : "NOTICE_PUBLISHED";
                String message = event ? "새 이벤트가 등록됐어요" : "새 공지가 등록됐어요";
                String title = (String) n.get("title");
                boolean all = audiences.contains("\"ALL\"");
                boolean pt = audiences.contains("\"PT\"");
                boolean membership = audiences.contains("\"MEMBERSHIP\"");
                // 이 센터를 지금 센터로 둔 회원 가운데 노출 대상에 맞는 사람 (전체 회원이거나 살아 있는 PT 이용권, 회원권이 있는 사람)
                List<Long> users = !(all || pt || membership) ? List.of() : jdbc.sql("""
                        select u.id from users u where u.center_id = :c and exists (select 1 from center_users cu where cu.user_id = u.id and cu.center_id = :c and cu.deleted_at is null
                          and (:all = 1
                            or (:pt = 1 and exists (select 1 from pt_tickets t where t.center_user_id = cu.id and t.deleted_at is null and t.refunded_at is null and t.started_on <= :today and t.expired_on >= :today
                                and (select count(*) from lessons l where l.pt_ticket_id = t.id and (l.status != 'CANCELED' or l.is_late_canceled = 1)) < t.lesson_count))
                            or (:ms = 1 and exists (select 1 from memberships m where m.center_user_id = cu.id and m.deleted_at is null and m.refunded_at is null and m.started_on <= :today and m.ended_on >= :today))))
                          and u.deleted_at is null order by u.id""")
                        .param("c", centerId).param("all", all ? 1 : 0).param("pt", pt ? 1 : 0).param("ms", membership ? 1 : 0).param("today", now.toLocalDate()).query(Long.class).list();
                List<Long> trainers = !audiences.contains("\"TRAINER\"") ? List.of() : jdbc.sql("""
                        select t.id from trainers t where t.center_id = :c and t.deleted_at is null
                          and exists (select 1 from center_trainers ct where ct.trainer_id = t.id and ct.center_id = :c and ct.status != 'RESIGNED') order by t.id""")
                        .param("c", centerId).query(Long.class).list();
                notifier.send("user", users, type, title, message, "notice", noticeId);
                notifier.send("trainer", trainers, type, title, message, "notice", noticeId);
                Map<String, Object> center = jdbc.sql("select name, owner_id from centers where id = :c").param("c", centerId).query().singleRow();
                notifier.send("owner", java.util.Collections.singletonList(idOrNull(center.get("owner_id"))), "OWNER_NOTICE_PUBLISHED", title + " 게시가 완료되었습니다.", (String) center.get("name"), "center", centerId);
            });
        }
    }

    /** PHP pt-health:purge — 매일 04:20, 계약이 끝난 PT 건강정보를 지우고 동의 내역을 철회로 남긴다 */
    @Scheduled(cron = "0 20 4 * * *", zone = ZONE)
    public void purgePtHealthRecords() {
        ptHealth.purge();
    }

    /** hq-notices:publish (매일 09:00) */
    @Scheduled(cron = "0 0 9 * * *", zone = ZONE)
    public void publishHqNotices() {
        hqNotices.publishDue();
    }

    /** membership-pauses:notify-ended (매일 09:00) */
    @Scheduled(cron = "0 0 9 * * *", zone = ZONE)
    public void notifyEndedPauses() {
        pauses.notifyEndedAll();
    }
}
