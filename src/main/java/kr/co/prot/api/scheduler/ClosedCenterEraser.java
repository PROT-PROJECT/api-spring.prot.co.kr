package kr.co.prot.api.scheduler;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.LongPredicate;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.SafeLog;
import kr.co.prot.api.owner.CenterExportController;
import kr.co.prot.api.pthealth.PtHealthRecords;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * 해지로 이용이 끝난 지점의 자료를 지운다 (Spring 전용). 대표가 자료를 내려받을 수 있는 30일이 지난 뒤다.
 * 결제, 계약 기록은 남기고 출석은 분리해 1년, 나머지는 회원 탈퇴와 같은 기준으로 지운다. 분류가 애매한 표(HELD)는 지우지 않는다.
 * 되돌릴 수 없어 prot.closed-center.erase=true 를 넣기 전에는 지울 건수만 로그에 남긴다
 */
@Component
public class ClosedCenterEraser {

    private static final Logger LOG = LoggerFactory.getLogger(ClosedCenterEraser.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    // 지점에 매인 표의 분류. 새 표가 생기면 시험이 여기에 넣으라고 알려 준다
    static final Set<String> ERASED = Set.of("reviews", "lessons", "workouts", "pt_bookings", "pt_booking_orders", "consultations", "lesson_requests", "inquiries",
            "check_ins", "pt_health_records", "center_app_usages", "center_hours", "center_facilities", "center_exercises", "availabilities", "notices");
    static final Set<String> KEPT = Set.of("center_subscriptions", "center_contracts", "payments", "memberships", "pt_tickets", "membership_products", "pt_products",
            "center_pt_products", "membership_pauses", "settlement_items", "settlement_confirmations", "consent_records", "check_in_retentions", "center_data_erasures", "product_contracts", "member_contracts");
    static final Set<String> HELD = Set.of("center_users", "users", "trainers", "owners", "center_trainers", "trainer_users", "trainer_pay_settings",
            "center_settlement_settings", "center_toss_keys", "center_transfers", "routines", "conversations", "coupons", "user_coupons", "point_histories",
            "owner_support_inquiries", "app_install_clicks");

    // 해지로 끝났고 자료 받는 기간이 지났고, 남은 이용권이 없고, 이번 종료 뒤에 아직 지우지 않은 지점
    private static final String ENDED = "from center_subscriptions s where s.status = 'ENDED' and s.end_reason = 'CANCELED' and s.is_exempt = 0 and s.billing_key is null and s.ended_at is not null"
            + " and " + CenterExportController.LAST_USED_ON + " < :before"
            + " and not exists (select 1 from center_data_erasures e where e.center_id = s.center_id and e.erased_at >= s.ended_at and e.completed_at is not null)";
    private static final String NO_LIVE_PASS = " and not exists (select 1 from memberships m where m.center_id = s.center_id and m.deleted_at is null and m.refunded_at is null and m.ended_on >= :today)"
            + " and not exists (select 1 from pt_tickets t where t.center_id = s.center_id and t.deleted_at is null and t.refunded_at is null and t.expired_on >= :today)";

    private static final String MINE = "center_id = :c";

    // 계정이 남은 회원의 출석은 두고 간다. 누적 출석일과 칭호를 출석 행에서 다시 세고, 탈퇴해도 7일 안에는 되살릴 수 있다 (탈퇴 정리 작업이 그때 분리한다)
    private static final String GONE_MEMBERS = "select cu.id from center_users cu where cu.center_id = :c and not exists (select 1 from users u where u.id in (cu.user_id, cu.withdrawn_user_id) and u.personal_info_erased_at is null)";

    /** 행을 지우거나(set 이 null) 칸을 비운다. 건수와 실행이 같은 조건을 쓴다 */
    private record Step(String table, String set, String where) {
        String name() {
            return set == null ? table : table + "." + set.substring(0, set.indexOf(' '));
        }
    }

    // 이번 종료의 기록만 본다. 지난 종료 때 끝내지 못한 기록은 그대로 둔다
    private static final String OPEN_RECORD = "center_id = :c and completed_at is null and erased_at >= (select s.ended_at from center_subscriptions s where s.center_id = :c)";

    // 앞 단계가 지우는 행을 뒤 단계가 가리키므로 자식 표를 먼저 둔다
    private static final List<Step> STEPS = List.of(
            new Step("reviews", null, MINE + " and not exists (select 1 from review_reports r where r.review_id = reviews.id and r.handled_at is null)"),
            new Step("lessons", "satisfaction_opinion = null", MINE + " and satisfaction_opinion is not null"),
            new Step("workout_sets", null, "workout_id in (select id from workouts where " + MINE + ")"),
            new Step("workouts", null, MINE),
            new Step("pt_bookings", "description = null", MINE + " and description is not null"),
            new Step("pt_booking_orders", "description = null", MINE + " and description is not null"),
            new Step("consultations", "description = null", MINE + " and description is not null"),
            new Step("consultations", "result = null", MINE + " and result is not null"),
            new Step("lesson_requests", "reason = null", MINE + " and type != 'RESTORE' and reason is not null"),
            new Step("center_app_usages", null, MINE),
            new Step("center_hours", null, MINE),
            new Step("center_facilities", null, MINE),
            new Step("center_exercises", null, MINE),
            new Step("availabilities", null, MINE),
            new Step("notice_views", null, "notice_id in (select id from notices where " + MINE + ")"));

    // 사진이 달린 표. 파일은 되돌릴 수 없어 위의 트랜잭션을 마친 뒤 한 행씩 지운다 (PHP 의 모델 이름, 표, 조건)
    private static final List<String[]> WITH_MEDIA = List.of(
            new String[] {"inquiry", "inquiries", MINE},
            new String[] {"notice", "notices", MINE},
            // 회원이 쓴 대화만. 수업 안내 카드와 처리하지 않은 신고가 있는 대화는 둔다
            new String[] {"message", "messages", "sender_type = 'user' and type not in ('" + String.join("', '", WithdrawnAccountEraser.LESSON_NOTICE_TYPES) + "')"
                    + " and conversation_id in (select id from conversations c where c." + MINE
                    + " and not exists (select 1 from conversation_reports r where r.conversation_id = c.id and r.handled_at is null))"});

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final CheckInRetention retention;
    private final WithdrawnAccountEraser eraser;
    private final PtHealthRecords health;
    private final boolean erase;

    ClosedCenterEraser(JdbcClient jdbc, TransactionTemplate tx, CheckInRetention retention, WithdrawnAccountEraser eraser, PtHealthRecords health,
                       @Value("${prot.closed-center.erase:false}") boolean erase) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.retention = retention;
        this.eraser = eraser;
        this.health = health;
        this.erase = erase;
    }

    @Scheduled(cron = "0 0 4 * * *", zone = "Asia/Seoul")
    public void eraseScheduled() {
        try {
            run(erase);
        } catch (RuntimeException e) {
            LOG.error("centers:erase-closed 실패", SafeLog.scrub(e));
        }
    }

    /** 지점 번호마다 표별 건수. apply 가 false 면 지우지 않고 센다 */
    Map<Long, Map<String, Long>> run(boolean apply) {
        return run(apply, id -> true);
    }

    /** include 로 고른 지점만 (시험이 DB 의 다른 지점을 지우지 않게) */
    Map<Long, Map<String, Long>> run(boolean apply, LongPredicate include) {
        Map<Long, Map<String, Long>> out = new LinkedHashMap<>();
        List<Long> ended = targets("select s.center_id " + ENDED + " order by s.center_id");
        List<Long> targets = targets("select s.center_id " + ENDED + NO_LIVE_PASS + " order by s.center_id");
        ended.stream().filter(id -> !targets.contains(id)).forEach(id -> LOG.warn("남은 이용권이 있어 지우지 않은 지점 center={}", id));
        RuntimeException failed = null;
        for (long center : targets.stream().filter(include::test).toList()) {
            try {
                Map<String, Long> counts = apply ? erase(center) : count(center);
                if (counts != null) {
                    out.put(center, counts);
                    LOG.info("{} center={} {}", apply ? "지점 자료를 지움" : "지울 지점 자료(지우지 않음)", center, counts);
                }
            } catch (RuntimeException e) {
                LOG.error("지점 자료를 지우지 못함 center={}", center, SafeLog.scrub(e));
                failed = e;
            }
        }
        if (failed != null) {
            throw failed;
        }
        return out;
    }

    private List<Long> targets(String sql) {
        LocalDate today = LocalDate.now(Dates.SEOUL);
        var query = jdbc.sql(sql).param("before", today.minusDays(CenterExportController.AFTER_END_DAYS).toString());
        return (sql.contains(":today") ? query.param("today", today) : query).query(Long.class).list();
    }

    private long count(String table, String where, long center) {
        return jdbc.sql("select count(*) from " + table + " where " + where).param("c", center).query(Long.class).single();
    }

    private Map<String, Long> count(long center) {
        Map<String, Long> counts = new LinkedHashMap<>();
        STEPS.forEach(s -> counts.put(s.name(), count(s.table(), s.where(), center)));
        counts.put("pt_health_records", count("pt_health_records", MINE, center));
        counts.put("check_ins", count("check_ins", "center_user_id in (" + GONE_MEMBERS + ")", center));
        WITH_MEDIA.forEach(m -> counts.put(m[1], count(m[1], m[2], center)));
        return counts;
    }

    /**
     * 한 트랜잭션에서 잠그고, 조건을 다시 보고, 사진 파일까지 지운다. 끝날 때까지 다시 이용 시작, 이용권 판매, 대화 신고가 기다리므로
     * 지우는 사이에 생긴 자료나 신고된 대화를 지우지 않는다. 그 사이 조건이 바뀌었으면 null.
     * 중간에 되돌려지면 이미 지운 파일의 행이 남고, 다음 날 다시 지운다
     */
    private Map<String, Long> erase(long center) {
        List<Long> left = new ArrayList<>();
        // lock-order-ok: 이 트랜잭션의 첫 문장들이 잠금이라 그 뒤의 일반 읽기는 잠금을 얻은 뒤의 값을 본다
        Map<String, Long> counts = tx.execute(status -> {
            // 구독(다시 이용) → 지점(이용권 판매) → 이용권(기간 변경) → 대화, 신고(신고, 이의). 일반 SELECT 보다 먼저 모두 잠근다
            lock("select id from center_subscriptions where center_id = :c for update", center);
            lock("select id from centers where id = :c for update", center);
            lock("select id from memberships where center_id = :c for update", center);
            lock("select id from pt_tickets where center_id = :c for update", center);
            lock("select id from conversations where center_id = :c for update", center);
            lock("select r.id from conversation_reports r join conversations c on c.id = r.conversation_id where c.center_id = :c for update", center);
            if (!targets("select s.center_id " + ENDED + NO_LIVE_PASS + " order by s.center_id").contains(center)) {
                return null;
            }
            Map<String, Long> done = count(center);
            // 건수는 처음 한 번만 남긴다. 사진 삭제가 실패해 다시 돌아도 처음 건수가 남는다
            if (jdbc.sql("select count(*) from center_data_erasures where " + OPEN_RECORD).param("c", center).query(Long.class).single() == 0) {
                jdbc.sql("insert into center_data_erasures (center_id, counts, erased_at) values (:c, cast(:j as json), :at)")
                        .param("c", center).param("j", JSON.writeValueAsString(done)).param("at", now()).update();
            }
            for (Step s : STEPS) {
                jdbc.sql((s.set() == null ? "delete from " + s.table() : "update " + s.table() + " set " + s.set()) + " where " + s.where()).param("c", center).update();
            }
            for (Map<String, Object> record : jdbc.sql("select * from pt_health_records where center_id = :c order by pt_ticket_id, id").param("c", center).query().listOfRows()) {
                health.deleteAndWithdraw(record);
            }
            retention.separate(jdbc.sql(GONE_MEMBERS).param("c", center).query(Long.class).list());
            for (String[] m : WITH_MEDIA) {
                for (Long id : jdbc.sql("select id from " + m[1] + " where " + m[2] + " order by id").param("c", center).query(Long.class).list()) {
                    if (eraser.eraseMedia(m[0], id, left)) {
                        jdbc.sql("delete from " + m[1] + " where id = :id").param("id", id).update();
                    }
                }
            }
            // 파일이 남으면 끝난 것으로 적지 않아 다음 날 다시 지운다
            if (left.isEmpty()) {
                jdbc.sql("update center_data_erasures set completed_at = :at where " + OPEN_RECORD).param("at", now()).param("c", center).update();
            }
            return done;
        });
        if (!left.isEmpty()) {
            throw new IllegalStateException("저장소에서 지우지 못한 파일이 있습니다. media id: " + left);
        }
        return counts;
    }

    private void lock(String sql, long center) {
        jdbc.sql(sql).param("c", center).query().listOfRows();
    }

    private static LocalDateTime now() {
        return LocalDateTime.now(Dates.SEOUL).withNano(0);
    }
}
