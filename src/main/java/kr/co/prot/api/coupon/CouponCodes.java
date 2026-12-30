package kr.co.prot.api.coupon;

import java.sql.Timestamp;
import java.util.Map;
import kr.co.prot.api.common.Dates;

/** 쿠폰 번호: PT-발급 월일-쿠폰 id (네 자리 이상). 회원 앱 화면에 보이고 대표가 확인한다 (회원, 대표 응답이 같은 값을 쓴다) */
public final class CouponCodes {

    private CouponCodes() {
    }

    public static String of(Map<String, Object> userCoupon) {
        Object issuedAt = userCoupon.get("issued_at");
        String issued = Dates.plain(issuedAt instanceof Timestamp t ? t.toLocalDateTime() : issuedAt);
        return "PT-" + issued.substring(5, 7) + issued.substring(8, 10) + "-" + String.format("%04d", ((Number) userCoupon.get("id")).longValue());
    }
}
