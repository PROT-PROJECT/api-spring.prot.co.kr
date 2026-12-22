package kr.co.prot.api.owner;

import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.ModelNotFoundException;
import kr.co.prot.api.common.Paginator;
import kr.co.prot.api.common.Rules;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\Owner\CouponController, PointController, UserCouponController 의 조회 */
@RestController
public class OwnerCouponController {

    private static final Map<String, String> TARGET_LABELS = Map.of("ALL", "전체 상품", "PT", "PT 상품", "PRODUCT", "특정 상품");
    private static final Map<String, String> REASONS = Map.of(
            "CHECK_IN", "센터 체크인", "STREAK_TWO_WEEKS", "2주 연속 출석 보너스", "STREAK_FOUR_WEEKS", "4주 연속 출석 보너스",
            "COUPON_EXCHANGE", "쿠폰 교환", "EXPIRE", "소멸", "ADJUST", "직원 조정");
    private static final Map<String, String> ATTRS = Map.of("per_page", "페이지 크기", "started_at", "시작일", "ended_at", "종료일");

    private final JdbcClient jdbc;
    private final OwnerCenter ownerCenter;

    public OwnerCouponController(JdbcClient jdbc, OwnerCenter ownerCenter) {
        this.jdbc = jdbc;
        this.ownerCenter = ownerCenter;
    }

    private long center(HttpServletRequest request) {
        return ownerCenter.currentOrFail(CurrentAccount.get().orElseThrow(), request.getHeader("X-Center-Id"));
    }

    @GetMapping("/api/owner/coupons")
    Map<String, Object> coupons(@RequestParam Map<String, String> params, HttpServletRequest request) {
        Rules rules = new Rules(params, ATTRS).integerBetween("page", 1, Integer.MAX_VALUE).integerBetween("per_page", 1, 50);
        rules.validate();
        long centerId = center(request);
        int perPage = rules.filled("per_page") ? Integer.parseInt(rules.get("per_page")) : 10;
        int page = Paginator.pageOf(params.get("page"));
        long total = jdbc.sql("select count(*) from coupons where center_id = :c and deleted_at is null").param("c", centerId).query(Long.class).single();
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : jdbc.sql("""
                select c.*, (select count(*) from user_coupons u where u.coupon_id = c.id) as issued_count,
                       (select count(*) from user_coupons u where u.coupon_id = c.id and u.used_at is not null) as used_count
                from coupons c where c.center_id = :c and c.deleted_at is null order by c.id desc limit :limit offset :offset""")
                .param("c", centerId).param("limit", perPage).param("offset", (long) (page - 1) * perPage).query().listOfRows()) {
            long id = ((Number) r.get("id")).longValue();
            List<Map<String, Object>> products = new ArrayList<>();
            List<String> names = new ArrayList<>();
            for (Map<String, Object> p : jdbc.sql("select p.id, p.name from coupon_pt_products cp join pt_products p on p.id = cp.pt_product_id and p.deleted_at is null where cp.coupon_id = :id order by cp.id").param("id", id).query().listOfRows()) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", ((Number) p.get("id")).longValue());
                m.put("name", p.get("name"));
                products.add(m);
                names.add((String) p.get("name"));
            }
            String target = (String) r.get("target");
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("name", r.get("name"));
            m.put("required_point", ((Number) r.get("required_point")).intValue());
            m.put("discount_amount", ((Number) r.get("discount_amount")).intValue());
            m.put("target", target);
            m.put("target_label", !"PRODUCT".equals(target) ? TARGET_LABELS.get(target) : names.isEmpty() ? "사용 가능한 상품 없음" : String.join(", ", names));
            m.put("pt_products", products);
            m.put("min_payment_amount", ((Number) r.get("min_payment_amount")).intValue());
            m.put("valid_days", ((Number) r.get("valid_days")).intValue());
            m.put("monthly_limit", r.get("monthly_limit") == null ? null : ((Number) r.get("monthly_limit")).intValue());
            m.put("is_visible", asInt(r.get("is_visible")));
            m.put("created_at", Dates.isoUtc(Dates.plain(ts(r.get("created_at")))));
            m.put("issued_count", ((Number) r.get("issued_count")).intValue());
            m.put("used_count", ((Number) r.get("used_count")).intValue());
            items.add(m);
        }
        return Paginator.of(items, total, page, perPage, request.getRequestURL().toString());
    }

    @GetMapping("/api/owner/points")
    Map<String, Object> points(@RequestParam Map<String, String> params, HttpServletRequest request) {
        Rules rules = new Rules(params, ATTRS).string("word", 50).integerBetween("page", 1, Integer.MAX_VALUE).integerBetween("per_page", 1, 50);
        rules.validate();
        long centerId = center(request);
        int perPage = rules.filled("per_page") ? Integer.parseInt(rules.get("per_page")) : 10;
        int page = Paginator.pageOf(params.get("page"));
        String where = " from center_users cu where cu.center_id = :c and cu.deleted_at is null and cu.user_id is not null" + (rules.filled("word") ? " and cu.name like :w" : "");
        Map<String, Object> bind = new HashMap<>();
        bind.put("c", centerId);
        bind.put("today", LocalDate.now(Dates.SEOUL));
        if (rules.filled("word")) {
            bind.put("w", "%" + rules.get("word") + "%");
        }
        long total = jdbc.sql("select count(*)" + where).params(bind).query(Long.class).single();
        String h = "select coalesce(sum(%s), 0) from point_histories h where h.user_id = cu.user_id and h.center_id = :c";
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : jdbc.sql("select cu.id, cu.name, cu.contact, "
                + "(" + h.formatted("h.remaining_point") + " and h.point > 0 and h.remaining_point > 0 and h.expires_on > :today) as point_balance, "
                + "(" + h.formatted("h.point") + " and h.point > 0) as earned_point, "
                + "(" + h.formatted("h.point") + " and h.point < 0 and h.reason != 'EXPIRE') as used_point, "
                + "(" + h.formatted("h.point") + " and h.reason = 'EXPIRE') as expired_point"
                + where + " order by point_balance desc, cu.name, cu.id limit :limit offset :offset")
                .params(bind).param("limit", perPage).param("offset", (long) (page - 1) * perPage).query().listOfRows()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", ((Number) r.get("id")).longValue());
            m.put("name", r.get("name"));
            m.put("contact", r.get("contact"));
            m.put("point_balance", ((Number) r.get("point_balance")).longValue());
            m.put("earned_point", ((Number) r.get("earned_point")).longValue());
            m.put("used_point", -((Number) r.get("used_point")).longValue());
            m.put("expired_point", -((Number) r.get("expired_point")).longValue());
            items.add(m);
        }
        return Paginator.of(items, total, page, perPage, request.getRequestURL().toString());
    }

    @GetMapping("/api/owner/points/summary")
    Map<String, Object> pointSummary(HttpServletRequest request) {
        long centerId = center(request);
        long sum = jdbc.sql("select coalesce(sum(remaining_point), 0) from point_histories where center_id = :c and point > 0 and remaining_point > 0 and expires_on > :today")
                .param("c", centerId).param("today", LocalDate.now(Dates.SEOUL)).query(Long.class).single();
        return ok(Map.of("total_balance", sum));
    }

    @GetMapping("/api/owner/points/center-users/{id}/histories")
    Map<String, Object> histories(@PathVariable("id") String idText, @RequestParam Map<String, String> params, HttpServletRequest request) {
        Rules rules = new Rules(params, ATTRS).integerBetween("page", 1, Integer.MAX_VALUE).integerBetween("per_page", 1, 50);
        rules.validate();
        long centerId = center(request);
        List<Map<String, Object>> found = idText.matches("\\d{1,18}")
                ? jdbc.sql("select * from center_users where id = :id and deleted_at is null").param("id", Long.parseLong(idText)).query().listOfRows() : List.of();
        if (found.isEmpty()) {
            throw new ModelNotFoundException("App\\Models\\CenterUser", idText);
        }
        Map<String, Object> cu = found.get(0);
        if (((Number) cu.get("center_id")).longValue() != centerId || cu.get("user_id") == null) {
            throw new FailedException("자기 헬스장 앱 회원의 포인트만 볼 수 있습니다.");
        }
        long userId = ((Number) cu.get("user_id")).longValue();
        int perPage = rules.filled("per_page") ? Integer.parseInt(rules.get("per_page")) : 10;
        int page = Paginator.pageOf(params.get("page"));
        long total = jdbc.sql("select count(*) from point_histories where user_id = :u and center_id = :c").param("u", userId).param("c", centerId).query(Long.class).single();
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : jdbc.sql("""
                select h.*, uc.name as coupon_name, o.name as owner_name from point_histories h
                left join user_coupons uc on uc.id = h.user_coupon_id left join owners o on o.id = h.owner_id
                where h.user_id = :u and h.center_id = :c order by h.id desc limit :limit offset :offset""")
                .param("u", userId).param("c", centerId).param("limit", perPage).param("offset", (long) (page - 1) * perPage).query().listOfRows()) {
            String reason = (String) r.get("reason");
            String couponName = (String) r.get("coupon_name");
            int point = ((Number) r.get("point")).intValue();
            String label = switch (reason) {
                case "COUPON_EXCHANGE" -> couponName != null ? couponName + " 교환" : REASONS.get(reason);
                case "ADJUST" -> "직원 조정: " + (r.get("memo") == null ? "" : r.get("memo"));
                default -> REASONS.get(reason);
            };
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", ((Number) r.get("id")).longValue());
            m.put("reason", reason);
            m.put("reason_label", label);
            m.put("point", point);
            m.put("remaining_point", point > 0 ? ((Number) r.get("remaining_point")).intValue() : null);
            m.put("expires_on", Dates.plain(r.get("expires_on")));
            m.put("created_at", Dates.isoUtc(Dates.plain(ts(r.get("created_at")))));
            m.put("owner_name", r.get("owner_name"));
            items.add(m);
        }
        return Paginator.of(items, total, page, perPage, request.getRequestURL().toString());
    }

    // 쿠폰 탭 조건 (UserCouponController::tabQuery)
    private static String tabWhere(String tab) {
        return switch (tab) {
            case "issued" -> " and uc.issued_at >= :from and uc.issued_at <= :to";
            case "used" -> " and uc.revoked_at is null and uc.used_at is not null and uc.used_at >= :from and uc.used_at <= :to";
            default -> " and uc.revoked_at is null and uc.used_at is null and uc.valid_until < :today and uc.valid_until between :fromDay and :toDay";
        };
    }

    private Map<String, Object> period(Rules rules, Map<String, Object> bind) {
        LocalDate today = LocalDate.now(Dates.SEOUL);
        LocalDate from = rules.filled("started_at") ? LocalDate.parse(rules.get("started_at").substring(0, 10)) : today.withDayOfMonth(1);
        LocalDate to = rules.filled("ended_at") ? LocalDate.parse(rules.get("ended_at").substring(0, 10)) : today;
        bind.put("from", from.atStartOfDay());
        bind.put("to", to.atTime(23, 59, 59));
        bind.put("fromDay", from);
        bind.put("toDay", to);
        bind.put("today", today);
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("started_at", from.toString());
        p.put("ended_at", to.toString());
        return p;
    }

    @GetMapping("/api/owner/user-coupons/summary")
    Map<String, Object> userCouponSummary(@RequestParam Map<String, String> params, HttpServletRequest request) {
        Rules rules = new Rules(params, ATTRS).date("started_at").date("ended_at").afterOrEqual("ended_at", "started_at");
        rules.validate();
        long centerId = center(request);
        Map<String, Object> bind = new HashMap<>();
        bind.put("c", centerId);
        Map<String, Object> d = period(rules, bind);
        String base = "select count(*) from user_coupons uc where uc.center_id = :c";
        d.put("issued_count", jdbc.sql(base + tabWhere("issued")).params(bind).query(Long.class).single());
        d.put("used_count", jdbc.sql(base + tabWhere("used")).params(bind).query(Long.class).single());
        d.put("used_discount_amount", jdbc.sql("select coalesce(sum(uc.discount_amount), 0) from user_coupons uc where uc.center_id = :c" + tabWhere("used")).params(bind).query(Long.class).single());
        d.put("expired_count", jdbc.sql(base + tabWhere("expired")).params(bind).query(Long.class).single());
        return ok(d);
    }

    @GetMapping("/api/owner/user-coupons")
    Map<String, Object> userCoupons(@RequestParam Map<String, String> params, HttpServletRequest request) {
        Rules rules = new Rules(params, ATTRS).required("tab").in("tab", List.of("issued", "used", "expired")).date("started_at").date("ended_at").afterOrEqual("ended_at", "started_at")
                .string("word", 50).integerBetween("page", 1, Integer.MAX_VALUE).integerBetween("per_page", 1, 50);
        rules.validate();
        long centerId = center(request);
        String tab = rules.get("tab");
        Map<String, Object> bind = new HashMap<>();
        bind.put("c", centerId);
        period(rules, bind);
        String where = " from user_coupons uc where uc.center_id = :c" + tabWhere(tab);
        if (rules.filled("word")) {
            where += " and uc.user_id in (select user_id from center_users where center_id = :c and name like :w)";
            bind.put("w", "%" + rules.get("word") + "%");
        }
        String order = switch (tab) { case "issued" -> "uc.issued_at"; case "used" -> "uc.used_at"; default -> "uc.valid_until"; };
        int perPage = rules.filled("per_page") ? Integer.parseInt(rules.get("per_page")) : 10;
        int page = Paginator.pageOf(params.get("page"));
        long total = jdbc.sql("select count(*)" + where).params(bind).query(Long.class).single();
        LocalDate today = LocalDate.now(Dates.SEOUL);
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : jdbc.sql("select uc.*, (select cu.name from center_users cu where cu.center_id = uc.center_id and cu.user_id = uc.user_id order by cu.id limit 1) as center_user_name, "
                + "p.product_name as p_name, p.amount as p_amount, p.paid_at as p_paid_at, ro.name as revoked_owner_name"
                + where.replace(" from user_coupons uc", " from user_coupons uc left join payments p on p.id = uc.payment_id left join owners ro on ro.id = uc.revoked_owner_id")
                + " order by " + order + " desc, uc.id desc limit :limit offset :offset")
                .params(bind).param("limit", perPage).param("offset", (long) (page - 1) * perPage).query().listOfRows()) {
            String target = (String) r.get("target");
            List<String> names = names(r.get("pt_products"));
            LocalDate validUntil = r.get("valid_until") instanceof java.sql.Date dt ? dt.toLocalDate() : LocalDate.parse(r.get("valid_until").toString());
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", ((Number) r.get("id")).longValue());
            m.put("coupon_id", ((Number) r.get("coupon_id")).longValue());
            m.put("name", r.get("name"));
            m.put("required_point", ((Number) r.get("required_point")).intValue());
            m.put("discount_amount", ((Number) r.get("discount_amount")).intValue());
            m.put("target", target);
            m.put("target_label", !"PRODUCT".equals(target) ? TARGET_LABELS.get(target) : names.isEmpty() ? "사용 가능한 상품 없음" : String.join(", ", names));
            m.put("min_payment_amount", ((Number) r.get("min_payment_amount")).intValue());
            m.put("valid_until", validUntil.toString());
            m.put("issued_at", Dates.plain(ts(r.get("issued_at"))));
            m.put("used_at", Dates.plain(ts(r.get("used_at"))));
            m.put("revoked_at", Dates.plain(ts(r.get("revoked_at"))));
            m.put("revoke_reason", r.get("revoke_reason"));
            m.put("status", r.get("revoked_at") != null ? "REVOKED" : r.get("used_at") != null ? "USED" : validUntil.isBefore(today) ? "EXPIRED" : "AVAILABLE");
            m.put("user_name", r.get("center_user_name"));
            if (r.get("payment_id") == null) {
                m.put("payment", null);
            } else {
                Map<String, Object> p = new LinkedHashMap<>();
                p.put("id", ((Number) r.get("payment_id")).longValue());
                p.put("product_name", r.get("p_name"));
                p.put("amount", ((Number) r.get("p_amount")).intValue());
                p.put("paid_at", Dates.plain(ts(r.get("p_paid_at"))));
                m.put("payment", p);
            }
            m.put("revoked_owner_name", r.get("revoked_owner_name"));
            items.add(m);
        }
        return Paginator.of(items, total, page, perPage, request.getRequestURL().toString());
    }

    private static List<String> names(Object json) {
        List<String> names = new ArrayList<>();
        if (json != null) {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("\"name\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"").matcher(json.toString());
            while (m.find()) {
                names.add(m.group(1).replace("\\\"", "\"").replace("\\\\", "\\"));
            }
        }
        return names;
    }

    private static Object ts(Object v) {
        return v instanceof java.sql.Timestamp t ? t.toLocalDateTime() : v;
    }

    private static int asInt(Object v) {
        return v instanceof Boolean b ? (b ? 1 : 0) : ((Number) v).intValue();
    }

    private static Map<String, Object> ok(Object data) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", data);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }
}
