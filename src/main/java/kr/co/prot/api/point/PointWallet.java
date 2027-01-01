package kr.co.prot.api.point;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.common.Dates;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** PHP App\Services\PointWallet — 회원이 센터에서 가진 포인트 (적립 묶음의 남은 값, 쓸 때는 만료가 빠른 묶음부터). 트랜잭션 안에서 부른다 */
@Component
public class PointWallet {

    private static final String USABLE = "user_id = :u and center_id = :c and point > 0 and remaining_point > 0 and expires_on > :today";

    private final JdbcClient jdbc;

    public PointWallet(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public long balance(long userId, long centerId) {
        return jdbc.sql("select coalesce(sum(remaining_point), 0) from point_histories where " + USABLE)
                .param("u", userId).param("c", centerId).param("today", LocalDate.now(Dates.SEOUL)).query(Long.class).single();
    }

    /** 만료일. PHP 의 addYears 는 2월 29일의 1년 뒤를 3월 1일로 넘긴다 (Java 의 plusYears 는 2월 28일) */
    public static LocalDate expiresOn(LocalDate earnedOn) {
        LocalDate next = earnedOn.plusYears(1);
        return earnedOn.getMonthValue() == 2 && earnedOn.getDayOfMonth() == 29 ? next.plusDays(1) : next;
    }

    /** 적립. 만료는 1년 뒤 (PointHistory::VALID_YEARS) */
    public long earn(long userId, long centerId, String reason, int point, Map<String, Object> extra) {
        LocalDateTime now = LocalDateTime.now(Dates.SEOUL);
        org.springframework.jdbc.support.GeneratedKeyHolder keys = new org.springframework.jdbc.support.GeneratedKeyHolder();
        jdbc.sql("insert into point_histories (user_id, center_id, reason, point, remaining_point, expires_on, check_in_id, user_coupon_id, memo, owner_id, created_at, updated_at) values (:u, :c, :r, :p, :p, :e, :ci, :uc, :memo, :o, :now, :now)")
                .param("u", userId).param("c", centerId).param("r", reason).param("p", point).param("e", expiresOn(LocalDate.now(Dates.SEOUL)))
                .param("ci", extra.get("check_in_id"), java.sql.Types.BIGINT).param("uc", extra.get("user_coupon_id"), java.sql.Types.BIGINT).param("memo", extra.get("memo"), java.sql.Types.VARCHAR).param("o", extra.get("owner_id"), java.sql.Types.BIGINT).param("now", now).update(keys);
        return keys.getKey().longValue();
    }

    /** 사용. 잔액이 모자라면 호출한 쪽이 먼저 막아야 한다 */
    public long spend(long userId, long centerId, String reason, int point, Long userCouponId, Long ownerId, String memo) {
        List<Map<String, Object>> lots = jdbc.sql("select id, remaining_point from point_histories where " + USABLE + " order by expires_on, id for update")
                .param("u", userId).param("c", centerId).param("today", LocalDate.now(Dates.SEOUL)).query().listOfRows();
        int left = point;
        LocalDateTime now = LocalDateTime.now(Dates.SEOUL);
        for (Map<String, Object> lot : lots) {
            if (left == 0) {
                break;
            }
            int remaining = ((Number) lot.get("remaining_point")).intValue();
            int used = Math.min(left, remaining);
            jdbc.sql("update point_histories set remaining_point = :r, updated_at = :now where id = :id").param("r", remaining - used).param("now", now).param("id", ((Number) lot.get("id")).longValue()).update();
            left -= used;
        }
        if (left > 0) {
            throw new IllegalStateException("포인트 잔액이 모자랍니다.");
        }
        org.springframework.jdbc.support.GeneratedKeyHolder keys = new org.springframework.jdbc.support.GeneratedKeyHolder();
        jdbc.sql("insert into point_histories (user_id, center_id, reason, point, remaining_point, expires_on, user_coupon_id, owner_id, memo, created_at, updated_at) values (:u, :c, :r, :p, 0, null, :uc, :o, :memo, :now, :now)")
                .param("u", userId).param("c", centerId).param("r", reason).param("p", -point)
                .param("uc", userCouponId, java.sql.Types.BIGINT).param("o", ownerId, java.sql.Types.BIGINT).param("memo", memo, java.sql.Types.VARCHAR).param("now", now).update(keys);
        return keys.getKey().longValue();
    }
}
