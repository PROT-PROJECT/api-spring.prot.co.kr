package kr.co.prot.api.admin;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import kr.co.prot.api.auth.SmsSender;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.ReportUrgency;
import kr.co.prot.api.common.SafeLog;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * 긴급 신고(ReportUrgency) 문자 알림. Spring 에만 있다.
 * 신고 접수는 PHP 가 받으므로 1분마다 처리 전 신고를 본다. 정기 작업(PROT_SCHEDULER_ENABLED)은 PHP 크론과 겹쳐 꺼 두므로 따로 돌고,
 * URGENT_REPORT_ADMIN_CONTACTS 가 있을 때만 켠다. 문자에는 이름, 신고 사유, 대화 내용을 넣지 않는다.
 * <ul>
 * <li>처음: 프로티 관리자, 이어서 지점 대표. 대표가 신고당한 쪽이면 대표에게는 보내지 않는다</li>
 * <li>운영시간(BusinessHours)으로 30분 뒤에도 확인이 없으면 관리자에게 한 번 더. 확인은 처리 완료, 처음 알린 뒤 담당자 배정·변경, 신고 뒤 원문 열람이다</li>
 * </ul>
 */
@Component
public class UrgentReportAlert {

    static final String ADMIN_MESSAGE = "[PROT] 긴급 신고가 접수됐습니다. 관리자 화면에서 확인해 주세요.";
    static final String OWNER_MESSAGE = "[PROT] 운영하시는 지점에 긴급 신고가 접수됐습니다. PROT 본사에서 확인합니다.";
    static final String REMINDER_MESSAGE = "[PROT] 긴급 신고를 30분째 확인하지 않았습니다. 관리자 화면에서 확인해 주세요.";

    private static final Logger LOG = LoggerFactory.getLogger(UrgentReportAlert.class);
    private static final int REMINDER_MINUTES = 30;
    private static final int MAX_OWNER_FAILURES = 30;
    private static final int STOP_WAIT_SECONDS = 15;
    private static final int STOP_FORCE_WAIT_SECONDS = 5;
    // 처음 켠 날 밀린 옛 신고까지 한꺼번에 보내지 않는다
    private static final int LOOKBACK_HOURS = 24;
    // 주말, 공휴일로 밀린 재알림을 보낼 수 있는 기간. 문자가 계속 실패해도 끝없이 다시 보내지 않는다
    private static final int REMINDER_LOOKBACK_DAYS = 14;

    private final JdbcClient jdbc;
    private final SmsSender sms;
    private final List<String> admins;
    private final boolean prod;
    private final List<String> testContacts;
    ScheduledExecutorService timer;
    int stopWaitSeconds = STOP_WAIT_SECONDS;

    public UrgentReportAlert(JdbcClient jdbc, SmsSender sms, @Value("${prot.urgent-report.admin-contacts:}") String adminContacts,
                             @Value("${prot.environment}") String environment, @Value("${prot.sms.test-contacts:}") String testContacts) {
        this.jdbc = jdbc;
        this.sms = sms;
        this.admins = contacts(adminContacts);
        this.prod = "prod".equals(environment);
        this.testContacts = contacts(testContacts);
    }

    private static List<String> contacts(String csv) {
        return Arrays.stream(csv.split(",")).map(c -> c.replaceAll("\\D", "")).filter(c -> !c.isEmpty()).distinct().toList();
    }

    @PostConstruct
    void start() {
        if (admins.isEmpty()) {
            LOG.info("긴급 신고 문자 알림 꺼짐 (URGENT_REPORT_ADMIN_CONTACTS 없음)");
            return;
        }
        LOG.info("긴급 신고 문자 알림 켜짐 (관리자 {}명)", admins.size());
        timer = Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "urgent-report-alert");
            thread.setDaemon(true);
            return thread;
        });
        timer.scheduleWithFixedDelay(() -> {
            // 여기서 예외가 새면 다시 돌지 않는다
            try {
                run(LocalDateTime.now(Dates.SEOUL).withNano(0));
            } catch (RuntimeException e) {
                LOG.error("긴급 신고 확인 실패", SafeLog.scrub(e));
            }
        }, 30, 60, TimeUnit.SECONDS);
    }

    // 돌고 있는 발송이 끝나길 기다린다. 표시만 남고 문자가 안 나간 채 끊기지 않게 하고, 오래 걸리면 끊고(발송은 실패로 돌아가 표시가 풀리고, 남은 신고는 처리하지 않는다) 끊긴 뒤 정리를 한 번 더 기다린다
    @PreDestroy
    void stop() {
        if (timer == null) {
            return;
        }
        timer.shutdown();
        try {
            if (!timer.awaitTermination(stopWaitSeconds, TimeUnit.SECONDS)) {
                timer.shutdownNow();
                if (!timer.awaitTermination(STOP_FORCE_WAIT_SECONDS, TimeUnit.SECONDS)) {
                    LOG.warn("긴급 신고 문자 알림이 종료를 기다려도 끝나지 않음");
                }
            }
        } catch (InterruptedException e) {
            timer.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    // ponytail: 1분마다 conversation_reports 전체를 훑는다. 신고가 수만 건이 되면 handled_at 색인을 붙인다
    void run(LocalDateTime now) {
        List<Map<String, Object>> reports = jdbc.sql("""
                        select r.id, r.created_at, c.type, c.assigned_admin_id,
                               a.report_id as alert_id, a.assigned_admin_id as first_admin_id, a.admin_sent_at, a.owner_sent_at, a.reminded_at,
                               o.contact as owner_contact, if(r.trainer_id is null, t.contact, cu.contact) as reported_contact,
                               exists (select 1 from admin_access_logs l where l.target_type = 'CONVERSATION' and l.target_id = c.id and l.created_at >= r.created_at) as is_viewed
                        from conversation_reports r
                        join conversations c on c.id = r.conversation_id
                        join centers ce on ce.id = c.center_id
                        left join owners o on o.id = ce.owner_id and o.deleted_at is null
                        left join trainers t on t.id = c.trainer_id
                        left join center_users cu on cu.id = c.center_user_id
                        left join urgent_report_alerts a on a.report_id = r.id
                        where r.handled_at is null and (r.created_at >= :since or a.admin_sent_at >= :remindSince and a.reminded_at is null) and r.reason in\s""" + ReportUrgency.SQL_IN + " order by r.id")
                .param("since", now.minusHours(LOOKBACK_HOURS))
                .param("remindSince", now.minusDays(REMINDER_LOOKBACK_DAYS))
                .query().listOfRows();
        LocalDateTime since = now.minusHours(LOOKBACK_HOURS);
        for (Map<String, Object> report : reports) {
            // 종료 때 끊겼으면(shutdownNow) 남은 신고는 다음 서버가 처리한다
            if (Thread.currentThread().isInterrupted()) {
                return;
            }
            alert(report, since, now);
        }
    }

    private void alert(Map<String, Object> report, LocalDateTime since, LocalDateTime now) {
        // 처음 알림은 24시간 안의 신고에만 보낸다. 그보다 오래된 신고는 주말, 공휴일을 건너 미뤄진 재알림만 본다
        boolean fresh = !time(report.get("created_at")).isBefore(since);
        long id = ((Number) report.get("id")).longValue();
        if (report.get("alert_id") == null) {
            jdbc.sql("insert ignore into urgent_report_alerts (report_id, assigned_admin_id) values (:id, :admin)")
                    .param("id", id).param("admin", report.get("assigned_admin_id"), java.sql.Types.BIGINT).update();
        }
        if (fresh && report.get("admin_sent_at") == null) {
            send(id, "admin_sent_at", admins, ADMIN_MESSAGE, now);
        }
        String owner = ownerToAlert(report);
        if (fresh && owner != null && report.get("owner_sent_at") == null) {
            send(id, "owner_sent_at", List.of(owner), OWNER_MESSAGE, now);
        }
        if (report.get("admin_sent_at") != null && report.get("reminded_at") == null && !isChecked(report)
                && !BusinessHours.after(jdbc, time(report.get("admin_sent_at")), REMINDER_MINUTES * 60).isAfter(now)) {
            send(id, "reminded_at", admins, REMINDER_MESSAGE, now);
        }
    }

    // datetime 열은 LocalDateTime, timestamp 열(created_at)은 Timestamp 로 온다. JVM 시간대가 서울이 아니어도 서울 시각이 되게 바꾼다
    private static LocalDateTime time(Object value) {
        return value instanceof java.sql.Timestamp t ? t.toInstant().atZone(Dates.SEOUL).toLocalDateTime() : (LocalDateTime) value;
    }

    // 대표와의 대화(OWNER_USER, OWNER_TRAINER)는 대표가 신고당한 쪽이다. 대표가 트레이너나 회원으로 신고당한 경우도 번호로 거른다
    private static String ownerToAlert(Map<String, Object> report) {
        Object owner = report.get("owner_contact");
        boolean accused = String.valueOf(report.get("type")).startsWith("OWNER_") || Objects.equals(owner, report.get("reported_contact"));
        return accused ? null : (String) owner;
    }

    // 담당자는 처리 뒤에도 남으므로 "배정돼 있다" 가 아니라 "처음 알린 뒤 바뀌었다" 를 본다
    private static boolean isChecked(Map<String, Object> report) {
        Object admin = report.get("assigned_admin_id");
        return ((Number) report.get("is_viewed")).intValue() == 1 || (admin != null && !Objects.equals(admin, report.get("first_admin_id")));
    }

    // column 은 위에서 넘기는 세 이름뿐이다
    private void send(long reportId, String column, List<String> contacts, String message, LocalDateTime now) {
        if (Thread.currentThread().isInterrupted()) {
            return;
        }
        // 대표 발송만 실패 횟수를 센다. 대표 번호가 계속 실패해도 관리자 알림은 24시간, 재알림은 14일 안에서 계속 다시 보낸다
        boolean capped = "owner_sent_at".equals(column);
        // 먼저 표시해 여러 대가 떠 있어도 한 곳만 보낸다
        int claimed = jdbc.sql("update urgent_report_alerts set " + column + " = :now where report_id = :id and " + column + " is null"
                        + (capped ? " and attempts < " + MAX_OWNER_FAILURES : ""))
                .param("now", now).param("id", reportId).update();
        if (claimed == 0) {
            return;
        }
        // PHP Sms::reaches 와 같다: 운영이 아니면 시험 번호에만 보낸다. 거른 번호는 다시 보내지 않는다
        List<String> targets = prod ? contacts : contacts.stream().filter(testContacts::contains).toList();
        if (targets.size() < contacts.size()) {
            LOG.info("운영이 아니라 긴급 신고 문자를 보내지 않음: {}건 (report_id={})", contacts.size() - targets.size(), reportId);
        }
        if (targets.isEmpty()) {
            return;
        }
        try {
            sms.send(targets, message);
        } catch (SmsSender.UnknownResultException e) {
            // 응답을 못 받았을 뿐 문자는 나갔을 수 있다. 표시를 남겨 1분마다 같은 문자를 다시 보내지 않는다 (재알림은 그대로 30분 뒤)
            LOG.error("긴급 신고 문자 결과를 알 수 없음, 다시 보내지 않음 (report_id={}, {})", reportId, column, SafeLog.scrub(e));
        } catch (RuntimeException e) {
            jdbc.sql("update urgent_report_alerts set " + column + " = null" + (capped ? ", attempts = attempts + 1" : "") + " where report_id = :id")
                    .param("id", reportId).update();
            LOG.error("긴급 신고 문자 발송 실패 (report_id={})", reportId, SafeLog.scrub(e));
        }
    }
}
