package kr.co.prot.api.notice;

import java.time.LocalDateTime;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.notification.Notifier;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * 공지 게시 알림 (PHP Notice::pushIfPublished). 푸시를 켠 글이 게시중이면 노출 대상에게 게시 알림을 한 번 보낸다.
 * 저장 직후(대표, 관리자 저장)와 예약 작업(notices:push)이 같이 부른다. 보낸 시각을 조건부로 채워 한 글에 한 번만 간다.
 * 부르는 쪽의 트랜잭션 안에서 쓴다: 알림은 그 트랜잭션이 커밋된 뒤에 나간다
 */
@Component
public class NoticePush {

    // 이용요금 결제가 끝난 센터는 뺀다 (CenterSubscription::scopeWhereUsable). 센터가 지워졌어도 이용할 수 있는 구독이면 포함이다
    private static final String USABLE = """
            exists (select 1 from center_subscriptions s where s.center_id = n.center_id and (
                s.is_exempt = 1 or s.status in ('ACTIVE', 'PAST_DUE')
                or (s.status = 'CANCEL_RESERVED' and s.period_ended_on >= :today)))
            """;
    private static final String WAITING = " from notices n where n.deleted_at is null and n.is_push = 1 and n.pushed_at is null and n.published_at <= :now and (n.ended_on is null or n.ended_on >= :today) and " + USABLE;

    private final JdbcClient jdbc;
    private final Notifier notifier;

    public NoticePush(JdbcClient jdbc, Notifier notifier) {
        this.jdbc = jdbc;
        this.notifier = notifier;
    }

    /** 게시 알림을 아직 보내지 않은 글 (예약 작업이 돈다) */
    public List<Long> waitingIds(LocalDateTime now) {
        return jdbc.sql("select n.id" + WAITING + " order by n.published_at, n.id").param("now", now).param("today", now.toLocalDate()).query(Long.class).list();
    }

    /**
     * 밤(21시 ~ 8시)에는 이벤트를 고르지 않는다. 보낸 시각이 빈 채로 남아 매분 도는 예약 작업이 아침 8시에 보낸다 (광고성 정보).
     * 읽은 뒤 바뀐 글은 DB 의 지금 값으로 다시 걸러 조건부로 보낸 시각을 채우고, 바뀐 행이 있을 때만 보낸다
     */
    public void pushIfPublished(long noticeId, LocalDateTime now) {
        boolean quiet = now.getHour() >= 21 || now.getHour() < 8;
        int claimed = jdbc.sql("update notices n set n.pushed_at = :now, n.updated_at = :now where n.id = :id" + WAITING.replace(" from notices n where", " and") + (quiet ? " and n.type != 'EVENT'" : ""))
                .param("now", now).param("id", noticeId).param("today", now.toLocalDate()).update();
        if (claimed == 0) {
            return;
        }
        Map<String, Object> n = jdbc.sql("select id, center_id, type, title, audiences from notices where id = :id").param("id", noticeId).query().singleRow();
        boolean event = "EVENT".equals(n.get("type"));
        String audiences = n.get("audiences") == null ? "[]" : n.get("audiences").toString();
        long centerId = ((Number) n.get("center_id")).longValue();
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
        Object ownerId = center.get("owner_id");
        notifier.send("owner", Collections.singletonList(ownerId == null ? null : ((Number) ownerId).longValue()), "OWNER_NOTICE_PUBLISHED", title + " 게시가 완료되었습니다.", (String) center.get("name"), "center", centerId);
    }
}
