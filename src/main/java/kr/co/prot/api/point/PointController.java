package kr.co.prot.api.point;

import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.auth.Account;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.center.CurrentCenter;
import kr.co.prot.api.common.Paginator;
import kr.co.prot.api.common.Rules;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\PointController — 지금 센터의 포인트 요약과 내역 */
@RestController
public class PointController {

    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    private static final int EXPIRE_NOTICE_DAYS = 30;
    private static final String DISABLED_MESSAGE = "포인트를 사용할 수 없는 매장입니다.";
    private static final Map<String, String> LABELS = Map.of(
            "CHECK_IN", "센터 체크인", "STREAK_TWO_WEEKS", "2주 연속 출석 보너스", "STREAK_FOUR_WEEKS", "4주 연속 출석 보너스",
            "COUPON_EXCHANGE", "쿠폰 교환", "EXPIRE", "소멸", "ADJUST", "직원 조정");
    // 쓸 수 있는 적립분 (PointHistory::scopeWhereUsable)
    private static final String USABLE = "user_id = :u and center_id = :c and point > 0 and remaining_point > 0 and expires_on > :today";

    private final CurrentCenter currentCenter;
    private final JdbcClient jdbc;

    public PointController(CurrentCenter currentCenter, JdbcClient jdbc) {
        this.currentCenter = currentCenter;
        this.jdbc = jdbc;
    }

    @GetMapping("/api/points")
    Map<String, Object> show(HttpServletRequest request) {
        Account user = CurrentAccount.get().orElseThrow();
        long centerId = currentCenter.idOrFail(user, request.getHeader("X-Center-Id"));
        LocalDate today = LocalDate.now(SEOUL);

        long balance = jdbc.sql("select coalesce(sum(remaining_point), 0) from point_histories where " + USABLE)
                .param("u", user.id()).param("c", centerId).param("today", today).query(Long.class).single();
        Map<String, Object> expiring = jdbc.sql("select coalesce(sum(remaining_point), 0) p, min(expires_on) e from point_histories where " + USABLE + " and expires_on <= :limit")
                .param("u", user.id()).param("c", centerId).param("today", today).param("limit", today.plusDays(EXPIRE_NOTICE_DAYS))
                .query((rs, n) -> { Map<String, Object> m = new LinkedHashMap<>(); m.put("point", rs.getLong("p")); m.put("on", rs.getString("e")); return m; }).single();
        long coupons = jdbc.sql("select count(*) from user_coupons where user_id = :u and center_id = :c and revoked_at is null and used_at is null and valid_until >= :today")
                .param("u", user.id()).param("c", centerId).param("today", today).query(Long.class).single();
        boolean enabled = jdbc.sql("select is_point_enabled from centers where id = :c").param("c", centerId).query(Integer.class).single() == 1;

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("is_point_enabled", enabled ? 1 : 0);
        data.put("balance", balance);
        data.put("expiring_point", expiring.get("point"));
        data.put("expiring_on", expiring.get("on"));
        data.put("available_coupon_count", coupons);
        data.put("is_menu_visible", enabled || balance > 0 || coupons > 0 ? 1 : 0);
        data.put("disabled_message", enabled ? null : DISABLED_MESSAGE);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", data);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }

    @GetMapping("/api/points/histories")
    Map<String, Object> histories(@RequestParam Map<String, String> params, HttpServletRequest request) {
        Rules rules = new Rules(params, Map.of("per_page", "페이지 크기"))
                .integerBetween("page", 1, Integer.MAX_VALUE).integerBetween("per_page", 1, 50);
        rules.validate();
        Account user = CurrentAccount.get().orElseThrow();
        long centerId = currentCenter.idOrFail(user, request.getHeader("X-Center-Id"));
        int perPage = rules.filled("per_page") ? Integer.parseInt(rules.get("per_page")) : 20;
        int page = Paginator.pageOf(params.get("page"));

        long total = jdbc.sql("select count(*) from point_histories where user_id = :u and center_id = :c")
                .param("u", user.id()).param("c", centerId).query(Long.class).single();
        List<Map<String, Object>> items = new ArrayList<>(jdbc.sql("""
                select h.id, h.reason, h.point, h.remaining_point, h.expires_on, h.memo, h.created_at, uc.name coupon_name
                from point_histories h left join user_coupons uc on uc.id = h.user_coupon_id
                where h.user_id = :u and h.center_id = :c order by h.id desc limit :limit offset :offset""")
                .param("u", user.id()).param("c", centerId).param("limit", perPage).param("offset", (long) (page - 1) * perPage)
                .query((rs, n) -> {
                    String reason = rs.getString("reason");
                    String couponName = rs.getString("coupon_name");
                    String label = switch (reason) {
                        case "COUPON_EXCHANGE" -> couponName != null ? couponName + " 교환" : LABELS.get(reason);
                        case "ADJUST" -> "직원 조정: " + (rs.getString("memo") == null ? "" : rs.getString("memo"));
                        default -> LABELS.get(reason);
                    };
                    int point = rs.getInt("point");
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", rs.getLong("id"));
                    m.put("reason", reason);
                    m.put("reason_label", label);
                    m.put("point", point);
                    m.put("remaining_point", point > 0 ? rs.getInt("remaining_point") : null);
                    m.put("expires_on", rs.getString("expires_on"));
                    m.put("created_at", isoUtc(rs.getString("created_at")));
                    return m;
                }).list());
        return Paginator.of(items, total, page, perPage, request.getRequestURL().toString());
    }

    // 리소스가 날짜를 그대로 내보내면 Laravel 은 UTC ISO 8601 (마이크로초 6자리 + Z) 로 직렬화한다
    private static String isoUtc(String dbValue) {
        if (dbValue == null) {
            return null;
        }
        return java.time.LocalDateTime.parse(dbValue.substring(0, 19).replace(' ', 'T')).atZone(SEOUL)
                .withZoneSameInstant(java.time.ZoneOffset.UTC)
                .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSSSS'Z'"));
    }
}
