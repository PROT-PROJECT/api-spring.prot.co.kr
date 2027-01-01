package kr.co.prot.api.membership;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * 통합 회원권. 두 지점이 같은 날짜로 회원권을 하나씩 갖는다. 판매 지점 행은 bundle_id 가 자기 id 이고 결제도 이 행에만 있다.
 * 이용 지점 행은 bundle_id 가 판매 행의 id 이고 가격은 0 이다. 기간, 환불, 삭제는 두 행이 같아야 해서 바꾸는 곳마다 여기서 다른 행에 옮긴다.
 * 판매 행 -> 이용 행 순서로 잠기도록 id 순으로 한 문장에 쓴다 (판매 행이 먼저 만들어져 id 가 작다)
 */
@Component
public class MembershipBundles {

    private final JdbcClient jdbc;

    public MembershipBundles(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** m 이 회원권 테이블의 별칭일 때, 이용 지점 행이 아닌 것 (묶음이 아니거나 판매 행) */
    public static final String NOT_USAGE_ROW = "(m.bundle_id is null or m.bundle_id = m.id)";

    /** 이용 지점 행: 묶음이면서 판매 행이 아닌 것 */
    public static boolean isUsageRow(Map<String, Object> membership) {
        Object bundle = membership.get("bundle_id");
        return bundle != null && ((Number) bundle).longValue() != ((Number) membership.get("id")).longValue();
    }

    /** 이 회원권과 같은 묶음의 다른 행 (id 순). 묶음이 아니면 빈 목록 */
    public List<Long> others(long membershipId) {
        Long bundle = jdbc.sql("select bundle_id from memberships where id = :id").param("id", membershipId).query(Long.class).optional().orElse(null);
        if (bundle == null) {
            return List.of();
        }
        return jdbc.sql("select id from memberships where bundle_id = :b and id <> :id order by id").param("b", bundle).param("id", membershipId).query(Long.class).list();
    }

    /** ids 와 그 묶음에 든 모든 행 (id 순). 묶음이 아닌 것은 그대로 */
    public List<Long> withBundles(List<Long> ids) {
        if (ids.isEmpty()) {
            return List.of();
        }
        return jdbc.sql("select id from memberships where id in (:ids) or bundle_id in (select bundle_id from memberships where id in (:ids) and bundle_id is not null) order by id")
                .param("ids", ids).query(Long.class).list();
    }

    /** 이 행의 묶음에 대표가 다른 지점의 행이 있는가 (지점을 넘긴 통합권). 휴회는 지점마다 따로 적용한다. 환불, 삭제, 관리자 수정은 두 행이 함께 간다 */
    public boolean separated(long membershipId) {
        return jdbc.sql("""
                select count(*) from memberships m join memberships o on o.bundle_id = m.bundle_id and o.id <> m.id
                join centers mine on mine.id = m.center_id join centers theirs on theirs.id = o.center_id
                where m.id = :id and mine.owner_id <> theirs.owner_id""").param("id", membershipId).query(Long.class).single() > 0;
    }

    /** 이 명부들의 회원권에 지점을 넘긴 통합권이 있는가 */
    public boolean anySeparated(List<Long> centerUserIds) {
        return jdbc.sql("""
                select count(*) from memberships m join memberships o on o.bundle_id = m.bundle_id and o.id <> m.id
                join centers mine on mine.id = m.center_id join centers theirs on theirs.id = o.center_id
                where m.center_user_id in (:ids) and mine.owner_id <> theirs.owner_id""").param("ids", centerUserIds).query(Long.class).single() > 0;
    }

    /**
     * 이 행의 시작일, 종료일이 움직인 일수만큼 같은 묶음의 다른 행을 움직인다. 두 행의 날짜가 같으면 그대로 옮긴 것과 같고,
     * 지점을 넘긴 뒤 한쪽만 휴회해 날짜가 달라진 행에는 그 차이가 넘어가지 않는다
     */
    public void shiftOthers(long membershipId, long startDays, long endDays, LocalDateTime now) {
        List<Long> others = others(membershipId);
        if (others.isEmpty() || (startDays == 0 && endDays == 0)) {
            return;
        }
        jdbc.sql("update memberships set updated_at = :now, started_on = date_add(started_on, interval :s day), ended_on = date_add(ended_on, interval :e day) where id in (:ids) and deleted_at is null")
                .param("s", startDays).param("e", endDays).param("now", now).param("ids", others).update();
    }

    /** 이 행의 환불 시각을 같은 묶음의 다른 행에 옮긴다 (이미 환불한 행은 그대로) */
    public void copyRefund(long membershipId, LocalDateTime refundedAt, LocalDateTime now) {
        List<Long> others = others(membershipId);
        if (others.isEmpty()) {
            return;
        }
        jdbc.sql("update memberships set refunded_at = :r, updated_at = :now where id in (:ids) and refunded_at is null and deleted_at is null")
                .param("r", refundedAt).param("now", now).param("ids", others).update();
    }
}
