package kr.co.prot.api.notification;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import kr.co.prot.api.common.Dates;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * PHP Services\Notifier + Jobs\SendNotification + Jobs\SendPush — 알림을 만들고 보낸다.
 * 설정 항목 확인, 알림 목록 저장, 기기마다 푸시 순서다. 사건의 트랜잭션이 커밋된 뒤에 한다 (롤백되면 알림이 생기지 않는다).
 * 푸시는 요청을 기다리게 하지 않고 따로 보낸다. 실패하면 60초 간격으로 3번까지 시도한다
 */
@Service
public class Notifier {

    private static final Logger LOG = LoggerFactory.getLogger(Notifier.class);
    private static final Map<String, String> TABLE = Map.of("user", "users", "trainer", "trainers", "owner", "owners");
    private static final Map<String, String> SETTING = new LinkedHashMap<>();
    // 마케팅 알림 푸시를 보내지 않는 시각 (Asia/Seoul 21:00 부터 08:00 전까지)
    private static final int QUIET_STARTED_HOUR = 21;
    private static final int QUIET_ENDED_HOUR = 8;
    private static final String MARKETING_LABEL = "(광고)";
    private static final String MARKETING_OPT_OUT_GUIDE = "무료 수신거부: 마이페이지 > 알림설정 > 헬스장 광고";
    // 종류마다 [설정 항목]. 목록에 저장하지 않는 종류는 MESSAGE_RECEIVED 뿐이다
    private static final Set<String> TYPES = Set.of("LESSON_REMINDER", "LESSON_ENDED", "JOURNAL_WRITTEN", "JOURNAL_MISSING", "PT_BOOKING_REQUESTED", "PT_BOOKING_CANCELED",
            "PT_BOOKING_RESCHEDULED", "PT_BOOKING_ACCEPTED", "PT_BOOKING_REJECTED", "AVAILABILITY_CHANGED", "CONSULTATION_ACCEPTED", "CONSULTATION_REJECTED", "USER_ASSIGNED",
            "NOTICE_PUBLISHED", "EVENT_PUBLISHED", "CHECK_IN", "MESSAGE_RECEIVED", "REVIEW_CREATED", "SATISFACTION_RECEIVED", "INQUIRY_ANSWERED", "ROUTINE_REMINDER", "CENTER_USAGE",
            "POINT_EXPIRING", "COUPON_EXPIRING", "PT_CANCEL_RULE_CHANGED", "LESSON_CONFIRM_REQUESTED", "LESSON_CONFIRM_DISPUTED", "LESSON_NO_SHOW", "LESSON_RESTORED",
            "OWNER_LESSON_DISPUTED", "OWNER_LESSON_RESTORED", "OWNER_INQUIRY_RECEIVED", "OWNER_CONSULTATION_REQUESTED", "OWNER_NOTICE_PUBLISHED", "OWNER_COUPON_USED",
            "OWNER_SUBSCRIPTION_PAID", "OWNER_HQ_NOTICE", "PAUSE_DECIDED", "MEMBER_PAUSED", "PAUSE_RELEASED", "OWNER_PAUSE_REQUESTED", "LESSON_REGISTERED",
            "LESSON_CANCELED", "LESSON_RESCHEDULED", "OWNER_SETTLEMENT_OBJECTED", "SETTLEMENT_ANSWERED", "OWNER_LESSON_REQUESTED", "LESSON_REQUEST_ANSWERED", "REPORT_RESULT");

    static {
        for (String t : List.of("PT_BOOKING_REQUESTED", "PT_BOOKING_CANCELED", "PT_BOOKING_RESCHEDULED")) {
            SETTING.put(t, "PT_BOOKING");
        }
        for (String t : List.of("PT_BOOKING_ACCEPTED", "PT_BOOKING_REJECTED", "CONSULTATION_ACCEPTED", "CONSULTATION_REJECTED")) {
            SETTING.put(t, "PT_REQUEST_RESULT");
        }
        SETTING.put("LESSON_REGISTERED", "PT_REQUEST_RESULT");
        SETTING.put("NOTICE_PUBLISHED", "NEWS");
        SETTING.put("EVENT_PUBLISHED", "NEWS");
        SETTING.put("CHECK_IN", "ATTENDANCE");
        SETTING.put("ROUTINE_REMINDER", "ATTENDANCE");
        SETTING.put("MESSAGE_RECEIVED", "MESSAGE");
    }

    private final JdbcClient jdbc;
    private final NotificationController urls;
    private final Fcm fcm;
    private final ScheduledExecutorService pushes = Executors.newScheduledThreadPool(4);

    public Notifier(JdbcClient jdbc, @org.springframework.context.annotation.Lazy NotificationController urls, Fcm fcm) {
        this.jdbc = jdbc;
        this.urls = urls;
        this.fcm = fcm;
    }

    /** PHP Lesson::notifyChanged — 수업이 취소되거나 시각이 바뀐 것을 회원(앱 연동)과 트레이너에게 알린다. message 는 예정 시각으로 문구를 만든다 */
    public void sendLessonChange(long lessonId, String type, java.util.function.UnaryOperator<String> message) {
        Map<String, Object> l = jdbc.sql("""
                select l.trainer_id, t.name as trainer_name, cu.name as member_name, u.id as user_id, date_format(l.scheduled_started_at, '%c월 %e일 %H:%i') as label
                from lessons l join center_users cu on cu.id = l.center_user_id join trainers t on t.id = l.trainer_id
                left join users u on u.id = cu.user_id and u.deleted_at is null where l.id = :id""").param("id", lessonId).query().singleRow();
        String body = message.apply((String) l.get("label"));
        send("user", java.util.Collections.singletonList(l.get("user_id") == null ? null : ((Number) l.get("user_id")).longValue()), type, (String) l.get("trainer_name"), body, "lesson", lessonId);
        send("trainer", List.of(((Number) l.get("trainer_id")).longValue()), type, (String) l.get("member_name"), body, "lesson", lessonId);
    }

    /** accountType: user, trainer, owner. notifiableType: 알림이 가리키는 행의 morph 값(lesson, pt_booking 등), 없으면 null */
    public void send(String accountType, Collection<Long> accountIds, String type, String title, String message, String notifiableType, Long notifiableId) {
        send(accountType, accountIds, type, title, message, notifiableType, notifiableId, null, null);
    }

    /** subjectType, subjectId: 대표 알림이 가리키는 일(문의, 상담, 수업, 휴회). 처리 상태(handle_status)를 보여 줄 때 쓴다 */
    public void send(String accountType, Collection<Long> accountIds, String type, String title, String message, String notifiableType, Long notifiableId, String subjectType, Long subjectId) {
        // 알 수 없는 종류면 사건 요청에서 바로 터지게 한다
        if (!TYPES.contains(type)) {
            throw new IllegalArgumentException("알 수 없는 알림 종류입니다: " + type);
        }
        List<Long> ids = accountIds.stream().filter(java.util.Objects::nonNull).distinct().toList();
        if (ids.isEmpty()) {
            return;
        }
        Runnable job = () -> {
            try {
                handle(accountType, ids, type, truncate(title, 100), truncate(message, 500), notifiableType, notifiableId, subjectType, subjectId);
            } catch (RuntimeException e) {
                LOG.error("알림을 만들지 못했습니다: type={}", type, kr.co.prot.api.common.SafeLog.scrub(e));
            }
        };
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    job.run();
                }
            });
        } else {
            job.run();
        }
    }

    private static String truncate(String text, int max) {
        return text.codePointCount(0, text.length()) <= max ? text : text.substring(0, text.offsetByCodePoints(0, max));
    }

    private void handle(String accountType, List<Long> ids, String type, String title, String message, String notifiableType, Long notifiableId, String subjectType, Long subjectId) {
        String table = TABLE.get(accountType);
        String settingType = SETTING.get(type);
        // 탈퇴(soft delete)한 사람은 빠진다. 설정 항목을 끈 사람은 목록에도 남기지 않고 푸시도 보내지 않는다
        List<Long> accounts = enabled(table, accountType, ids, settingType, null);
        if (accounts.isEmpty()) {
            return;
        }
        boolean listed = !"MESSAGE_RECEIVED".equals(type);
        Map<Long, Long> notificationIds = new LinkedHashMap<>();
        if (listed) {
            LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
            for (Long id : accounts) {
                GeneratedKeyHolder keys = new GeneratedKeyHolder();
                jdbc.sql("""
                        insert into notifications (account_type, account_id, type, title, message, notifiable_type, notifiable_id, subject_type, subject_id, read_at, created_at, updated_at)
                        values (:at, :id, :type, :title, :message, :nt, :ni, :st, :si, null, :now, :now)""")
                        .param("at", accountType).param("id", id).param("type", type).param("title", title).param("message", message)
                        .param("nt", notifiableType, java.sql.Types.VARCHAR).param("ni", notifiableId, java.sql.Types.BIGINT).param("st", subjectType, java.sql.Types.VARCHAR).param("si", subjectId, java.sql.Types.BIGINT).param("now", now).update(keys);
                notificationIds.put(id, keys.getKey().longValue());
            }
        }
        // 대표는 웹 알림 목록만 쓴다. 푸시 기기와 알림 설정이 없다
        if ("owner".equals(accountType)) {
            return;
        }
        boolean marketing = "EVENT_PUBLISHED".equals(type);
        int hour = LocalDateTime.now(Dates.SEOUL).getHour();
        if (marketing && (hour >= QUIET_STARTED_HOUR || hour < QUIET_ENDED_HOUR)) {
            return;
        }
        // 푸시 알림 허용을 끈 사람과 마케팅 수신에 동의하지 않은 사람(마케팅 알림일 때)은 목록에만 남는다
        // 지점 광고는 그 지점 광고에 동의한 사람에게만 보낸다 (지점을 적은 MARKETING 동의 기록)
        Long marketingCenterId = marketing ? jdbc.sql("select center_id from notices where id = :id").param("id", notifiableId).query(Long.class).optional().orElseThrow() : null;
        List<Long> pushAccounts = enabled(table, accountType, accounts, "PUSH", marketingCenterId);
        if (pushAccounts.isEmpty()) {
            return;
        }
        boolean trainerApp = "trainer".equals(accountType);
        String appPath = trainerApp ? "/trainer" : "";
        String url = urls.url(type, notifiableType, notifiableId, trainerApp);
        String pushTitle = title;
        String pushBody = message;
        if (marketing) {
            String[] content = marketingContent(title, message, notifiableId);
            pushTitle = content[0];
            pushBody = content[1];
        }
        String finalUrl = url != null ? url : appPath + "/notifications";
        for (Map<String, Object> t : jdbc.sql("select id, token, account_id from push_tokens where account_type = :at and account_id in (:ids)")
                .param("at", accountType).param("ids", pushAccounts).query().listOfRows()) {
            long accountId = ((Number) t.get("account_id")).longValue();
            Long centerId = trainerApp ? urls.trainerCenterId(type, url, notifiableType, notifiableId, accountId) : null;
            schedulePush(((Number) t.get("id")).longValue(), accountType, accountId, (String) t.get("token"), pushTitle, pushBody, finalUrl, notificationIds.get(accountId), centerId, marketingCenterId, 1);
        }
    }

    // 광고 시각이 아니고, 푸시와 소식 알림을 켜 두었고, 그 지점 광고 동의가 남아 있는지
    private boolean canSendMarketing(String accountType, long accountId, long centerId) {
        int hour = LocalDateTime.now(Dates.SEOUL).getHour();
        if (hour >= QUIET_STARTED_HOUR || hour < QUIET_ENDED_HOUR) {
            return false;
        }
        String table = TABLE.get(accountType);
        return !enabled(table, accountType, List.of(accountId), "PUSH", centerId).isEmpty()
                && !enabled(table, accountType, List.of(accountId), SETTING.get("EVENT_PUBLISHED"), null).isEmpty();
    }

    // 지워지지 않았고 그 설정 항목을 끄지 않은 계정 (settingType 이 null 이면 설정은 보지 않는다). marketingCenterId 가 있으면 그 지점 광고에 동의한 계정만
    private List<Long> enabled(String table, String accountType, List<Long> ids, String settingType, Long marketingCenterId) {
        StringBuilder sql = new StringBuilder("select a.id from " + table + " a where a.id in (:ids) and a.deleted_at is null");
        if (settingType != null) {
            sql.append(" and not exists (select 1 from notification_settings s where s.account_type = :at and s.account_id = a.id and s.type = :st and s.is_enabled = 0)");
        }
        if (marketingCenterId != null) {
            sql.append(" and exists (select 1 from consent_records cr where cr.account_type = :ct and cr.account_id = a.id and cr.document = 'MARKETING' and cr.center_id = :mc and cr.withdrawn_at is null)");
        }
        sql.append(" order by a.id");
        JdbcClient.StatementSpec spec = jdbc.sql(sql.toString()).param("ids", ids);
        if (settingType != null) {
            spec = spec.param("at", accountType).param("st", settingType);
        }
        if (marketingCenterId != null) {
            spec = spec.param("ct", accountType).param("mc", marketingCenterId);
        }
        return new ArrayList<>(spec.query(Long.class).list());
    }

    // 마케팅 알림 푸시의 [제목, 내용]. 시작에 (광고)와 헬스장 이름, 전화번호(없으면 주소), 끝에 무료 수신거부 방법 (정보통신망법 시행령 별표 6)
    private String[] marketingContent(String title, String message, Long noticeId) {
        Map<String, Object> center = jdbc.sql("select c.name, c.contact, c.address from notices n join centers c on c.id = n.center_id where n.id = :id").param("id", noticeId)
                .query().listOfRows().stream().findFirst().orElseThrow();
        String contact = center.get("contact") == null ? (String) center.get("address") : hyphen((String) center.get("contact"));
        String bare = title.startsWith(MARKETING_LABEL) ? title.substring(MARKETING_LABEL.length()) : title;
        bare = bare.stripLeading();
        return new String[] {MARKETING_LABEL + " " + bare, MARKETING_LABEL + " " + center.get("name") + " (" + contact + ") " + message + "\n" + MARKETING_OPT_OUT_GUIDE};
    }

    // PHP StringUtils::addHyphen
    static String hyphen(String contact) {
        if (contact.startsWith("02")) {
            return contact.replaceFirst("^(02)(\\d{3,4})(\\d{4})$", "$1-$2-$3");
        }
        if (contact.startsWith("1") && contact.length() == 8) {
            return contact.replaceFirst("^(\\d{4})(\\d{4})$", "$1-$2");
        }
        return contact.replaceFirst("^(\\d{3})(\\d{3,4})(\\d{4})$", "$1-$2-$3");
    }

    private void schedulePush(long pushTokenId, String accountType, long accountId, String token, String title, String body, String url, Long notificationId, Long centerId, Long marketingCenterId, int attempt) {
        pushes.schedule(() -> {
            try {
                // 잡이 도는 사이 로그아웃했거나 다른 계정으로 옮겨진 기기에는 보내지 않는다
                boolean still = jdbc.sql("select count(*) from push_tokens where id = :id and account_type = :at and account_id = :a").param("id", pushTokenId)
                        .param("at", accountType).param("a", accountId).query(Long.class).single() > 0;
                if (!still) {
                    return;
                }
                // 광고는 다시 보낼 때도 시각과 동의를 확인한다
                if (attempt > 1 && marketingCenterId != null && !canSendMarketing(accountType, accountId, marketingCenterId)) {
                    return;
                }
                // FCM 이 없어진 토큰이라고 답하면 지우고 끝낸다
                if (!fcm.send(token, title, body, url, notificationId, centerId)) {
                    jdbc.sql("delete from push_tokens where id = :id").param("id", pushTokenId).update();
                }
            } catch (Exception e) {
                if (attempt < 3) {
                    schedulePush(pushTokenId, accountType, accountId, token, title, body, url, notificationId, centerId, marketingCenterId, attempt + 1);
                } else {
                    LOG.error("푸시를 보내지 못했습니다: token_id={}", pushTokenId, kr.co.prot.api.common.SafeLog.scrub(e));
                }
            }
        }, attempt == 1 ? 0 : 60, TimeUnit.SECONDS);
    }
}
