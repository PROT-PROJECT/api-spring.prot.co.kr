package kr.co.prot.api.coupon;

import jakarta.servlet.http.HttpServletRequest;
import java.text.NumberFormat;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import kr.co.prot.api.auth.Account;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.center.CurrentCenter;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.Paginator;
import kr.co.prot.api.common.Rules;
import org.springframework.jdbc.core.simple.JdbcClient;
import java.time.LocalDateTime;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.ModelNotFoundException;
import kr.co.prot.api.common.Rules;
import kr.co.prot.api.point.PointWallet;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\CouponController::index(교환할 수 있는 쿠폰)와 UserCouponController::index(내 쿠폰 탭). 교환, 결제용 쿠폰은 아직 PHP */
@RestController
public class CouponController {

    private static final Map<String, String> TARGET_LABELS = Map.of("ALL", "전체 상품", "PT", "PT 상품", "PRODUCT", "특정 상품");
    private static final String NO_PT_PRODUCT = "사용 가능한 상품 없음";
    private static final String POINT_DISABLED = "포인트를 사용할 수 없는 매장입니다.";
    private static final String OK = "성공적으로 처리되었습니다.";

    private final CurrentCenter currentCenter;
    private final JdbcClient jdbc;
    private final PointWallet wallet;
    private final TransactionTemplate tx;

    public CouponController(CurrentCenter currentCenter, JdbcClient jdbc, PointWallet wallet, TransactionTemplate tx) {
        this.currentCenter = currentCenter;
        this.jdbc = jdbc;
        this.wallet = wallet;
        this.tx = tx;
    }

    /** PHP Api\\CouponController::exchange — 포인트로 쿠폰을 교환한다. 같은 exchange_key 로 다시 보내면 처음 결과를 돌려준다 */
    @PostMapping("/api/coupons/{id}/exchange")
    Map<String, Object> exchange(@PathVariable("id") String idText, @RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        List<Map<String, Object>> found = idText.matches("\\d{1,18}")
                ? jdbc.sql("select * from coupons where id = :id").param("id", Long.parseLong(idText)).query().listOfRows() : List.of();
        if (found.isEmpty()) {
            throw new ModelNotFoundException("App\\Models\\Coupon", idText);
        }
        Map<String, Object> coupon = found.get(0);
        Rules rules = Rules.ofBody(Map.of(), Map.of());
        Object raw = body == null ? null : body.get("exchange_key");
        if (raw != null && !(raw instanceof String)) {
            rules.addError("exchange_key", "exchange key", ":attribute(은)는 문자열이어야 합니다.");
        } else {
            rules = Rules.ofBody(body, Map.of()).required("exchange_key").string("exchange_key", 64);
        }
        rules.validate();
        Account user = CurrentAccount.get().orElseThrow();
        long centerId = currentCenter.idOrFail(user, request.getHeader("X-Center-Id"));
        if (((Number) coupon.get("center_id")).longValue() != centerId) {
            throw new FailedException("지금은 교환할 수 없는 쿠폰이에요.");
        }
        String key = rules.get("exchange_key");
        long couponId = ((Number) coupon.get("id")).longValue();
        Object result = tx.execute(status -> {
            jdbc.sql("select id from users where id = :u for update").param("u", user.id()).query().listOfRows();
            List<Map<String, Object>> done = jdbc.sql("select * from user_coupons where user_id = :u and exchange_key = :k").param("u", user.id()).param("k", key).query().listOfRows();
            if (!done.isEmpty()) {
                return ((Number) done.get(0).get("coupon_id")).longValue() == couponId ? (Object) done.get(0) : "요청을 처리할 수 없어요. 화면을 다시 열어주세요.";
            }
            List<Map<String, Object>> fresh = jdbc.sql("select c.*, ce.is_point_enabled from coupons c join centers ce on ce.id = c.center_id where c.id = :id and c.deleted_at is null").param("id", couponId).query().listOfRows();
            List<Map<String, Object>> products = jdbc.sql("select p.id, p.name from coupon_pt_products cp join pt_products p on p.id = cp.pt_product_id and p.deleted_at is null where cp.coupon_id = :id order by cp.id").param("id", couponId).query().listOfRows();
            if (fresh.isEmpty()) {
                return "지금은 교환할 수 없는 쿠폰이에요.";
            }
            Map<String, Object> c = fresh.get(0);
            String target = (String) c.get("target");
            boolean visible = c.get("is_visible") instanceof Boolean b ? b : ((Number) c.get("is_visible")).intValue() == 1;
            if (!visible || ("PRODUCT".equals(target) && products.isEmpty())) {
                return "지금은 교환할 수 없는 쿠폰이에요.";
            }
            LocalDate today = LocalDate.now(Dates.SEOUL);
            long balance = wallet.balance(user.id(), centerId);
            long issued = jdbc.sql("select count(*) from user_coupons where coupon_id = :c and user_id = :u and issued_at >= :from and issued_at <= :to")
                    .param("c", couponId).param("u", user.id()).param("from", today.withDayOfMonth(1).atStartOfDay()).param("to", today.withDayOfMonth(today.lengthOfMonth()).atTime(23, 59, 59)).query(Long.class).single();
            int required = ((Number) c.get("required_point")).intValue();
            boolean enabled = c.get("is_point_enabled") instanceof Boolean b2 ? b2 : ((Number) c.get("is_point_enabled")).intValue() == 1;
            Integer limit = c.get("monthly_limit") == null ? null : ((Number) c.get("monthly_limit")).intValue();
            if (!enabled) {
                return POINT_DISABLED;
            }
            if (limit != null && issued >= limit) {
                return "이번 달에는 더 교환할 수 없어요. (한 달 " + limit + "장)";
            }
            if (required - balance > 0) {
                return String.format("%,d P가 모자라요.", required - balance);
            }
            LocalDateTime now = LocalDateTime.now(Dates.SEOUL);
            String productsJson = null;
            if ("PRODUCT".equals(target)) {
                StringBuilder sb = new StringBuilder("[");
                for (int i = 0; i < products.size(); i++) {
                    sb.append(i == 0 ? "" : ",").append("{\"id\":").append(products.get(i).get("id")).append(",\"name\":").append(jsonString((String) products.get(i).get("name"))).append("}");
                }
                productsJson = sb.append("]").toString();
            }
            jdbc.sql("insert into user_coupons (user_id, center_id, coupon_id, exchange_key, name, required_point, discount_amount, target, pt_products, min_payment_amount, valid_until, issued_at, created_at, updated_at) values (:u, :c, :cp, :k, :n, :rp, :da, :t, :pp, :mp, :vu, :now, :now, :now)")
                    .param("u", user.id()).param("c", centerId).param("cp", couponId).param("k", key).param("n", c.get("name")).param("rp", required)
                    .param("da", ((Number) c.get("discount_amount")).intValue()).param("t", target).param("pp", productsJson, java.sql.Types.VARCHAR)
                    .param("mp", ((Number) c.get("min_payment_amount")).intValue()).param("vu", today.plusDays(((Number) c.get("valid_days")).longValue() - 1)).param("now", now).update();
            Map<String, Object> created = jdbc.sql("select * from user_coupons where user_id = :u and exchange_key = :k").param("u", user.id()).param("k", key).query().listOfRows().get(0);
            wallet.spend(user.id(), centerId, "COUPON_EXCHANGE", required, ((Number) created.get("id")).longValue(), null, null);
            return created;
        });
        if (result instanceof String message) {
            throw new FailedException(message);
        }
        @SuppressWarnings("unchecked") Map<String, Object> userCoupon = (Map<String, Object>) result;
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("user_coupon", item(userCoupon, LocalDate.now(Dates.SEOUL)));
        data.put("balance", wallet.balance(user.id(), centerId));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", true);
        out.put("data", data);
        out.put("message", OK);
        return out;
    }

    // PHP json_encode 와 같게: 한글은 유니코드 이스케이프, 슬래시도 이스케이프 (MySQL json 칸은 어차피 같은 값으로 정리해 저장한다)
    private static String jsonString(String v) {
        StringBuilder sb = new StringBuilder("\"");
        for (char ch : v.toCharArray()) {
            switch (ch) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '/' -> sb.append("\\/");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> sb.append(ch < 0x20 || ch > 0x7e ? String.format("\\u%04x", (int) ch) : String.valueOf(ch));
            }
        }
        return sb.append("\"").toString();
    }

    @GetMapping("/api/coupons")
    Map<String, Object> coupons(HttpServletRequest request) {
        Account user = CurrentAccount.get().orElseThrow();
        long centerId = currentCenter.idOrFail(user, request.getHeader("X-Center-Id"));
        LocalDate today = LocalDate.now(Dates.SEOUL);

        long balance = jdbc.sql("select coalesce(sum(remaining_point), 0) from point_histories where user_id = :u and center_id = :c and point > 0 and remaining_point > 0 and expires_on > :today")
                .param("u", user.id()).param("c", centerId).param("today", today).query(Long.class).single();
        boolean pointEnabled = jdbc.sql("select is_point_enabled from centers where id = :c").param("c", centerId).query(Integer.class).single() == 1;

        List<Map<String, Object>> rows = jdbc.sql("""
                select c.*, (select count(*) from user_coupons uc where uc.coupon_id = c.id and uc.user_id = :u
                              and uc.issued_at >= :from and uc.issued_at <= :to) as issued_this_month_count
                from coupons c where c.center_id = :c and c.deleted_at is null and c.is_visible = 1
                  and (c.target != 'PRODUCT' or exists (select 1 from coupon_pt_products cp join pt_products p on p.id = cp.pt_product_id and p.deleted_at is null where cp.coupon_id = c.id))
                order by c.required_point, c.id""")
                .param("u", user.id()).param("c", centerId)
                .param("from", today.withDayOfMonth(1).atStartOfDay()).param("to", today.withDayOfMonth(today.lengthOfMonth()).atTime(23, 59, 59))
                .query().listOfRows();

        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            long id = ((Number) r.get("id")).longValue();
            List<Map<String, Object>> products = jdbc.sql("select p.id, p.name from coupon_pt_products cp join pt_products p on p.id = cp.pt_product_id and p.deleted_at is null where cp.coupon_id = :id order by cp.id")
                    .param("id", id).query().listOfRows().stream().map(x -> {
                        Map<String, Object> m = new LinkedHashMap<>();
                        m.put("id", ((Number) x.get("id")).longValue());
                        m.put("name", x.get("name"));
                        return m;
                    }).toList();
            String target = (String) r.get("target");
            int required = ((Number) r.get("required_point")).intValue();
            Integer monthlyLimit = r.get("monthly_limit") == null ? null : ((Number) r.get("monthly_limit")).intValue();
            int issued = ((Number) r.get("issued_this_month_count")).intValue();

            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("name", r.get("name"));
            m.put("required_point", required);
            m.put("discount_amount", ((Number) r.get("discount_amount")).intValue());
            m.put("target", target);
            m.put("target_label", describeTarget(target, products.stream().map(x -> (String) x.get("name")).toList()));
            m.put("pt_products", products);
            m.put("min_payment_amount", ((Number) r.get("min_payment_amount")).intValue());
            m.put("valid_days", ((Number) r.get("valid_days")).intValue());
            m.put("monthly_limit", monthlyLimit);
            m.put("is_visible", asInt(r.get("is_visible")));
            m.put("created_at", Dates.isoUtc(text(r.get("created_at"))));
            // 교환 가능 여부 (Coupon::getExchangeRejectedMessage)
            long shortage = required - balance;
            boolean limitReached = monthlyLimit != null && issued >= monthlyLimit;
            String rejected = !pointEnabled ? POINT_DISABLED
                    : limitReached ? "이번 달에는 더 교환할 수 없어요. (한 달 " + monthlyLimit + "장)"
                    : shortage > 0 ? NumberFormat.getIntegerInstance(Locale.US).format(shortage) + " P가 모자라요." : null;
            m.put("issued_this_month_count", issued);
            m.put("shortage_point", Math.max(0, shortage));
            m.put("exchange_rejected_message", rejected);
            m.put("exchange_state", rejected == null ? "available" : (!pointEnabled || limitReached ? "unavailable" : "shortage"));
            items.add(m);
        }

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("balance", balance);
        data.put("is_point_enabled", pointEnabled ? 1 : 0);
        data.put("coupons", items);
        return ok(data);
    }

    @GetMapping("/api/user-coupons")
    Map<String, Object> userCoupons(@RequestParam Map<String, String> params, HttpServletRequest request) {
        Rules rules = new Rules(params, Map.of("per_page", "페이지 크기"))
                .required("tab").in("tab", List.of("available", "used", "expired"))
                .integerBetween("page", 1, Integer.MAX_VALUE).integerBetween("per_page", 1, 50);
        rules.validate();
        Account user = CurrentAccount.get().orElseThrow();
        long centerId = currentCenter.idOrFail(user, request.getHeader("X-Center-Id"));
        LocalDate today = LocalDate.now(Dates.SEOUL);

        // UserCoupon::scopeWhereTab
        String tab = switch (rules.get("tab")) {
            case "available" -> "revoked_at is null and used_at is null and valid_until >= :today";
            case "used" -> "revoked_at is null and used_at is not null";
            default -> "(revoked_at is null and used_at is null and valid_until < :today) or revoked_at is not null";
        };
        String where = " from user_coupons where user_id = :u and center_id = :c and (" + tab + ")";
        int perPage = rules.filled("per_page") ? Integer.parseInt(rules.get("per_page")) : 20;
        int page = Paginator.pageOf(params.get("page"));

        long total = jdbc.sql("select count(*)" + where).param("u", user.id()).param("c", centerId).param("today", today).query(Long.class).single();
        List<Map<String, Object>> rows = jdbc.sql("select *" + where + " order by issued_at desc, id desc limit :limit offset :offset")
                .param("u", user.id()).param("c", centerId).param("today", today)
                .param("limit", perPage).param("offset", (long) (page - 1) * perPage).query().listOfRows();

        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> m = item(r, today);
            items.add(m);
        }
        return Paginator.of(items, total, page, perPage, request.getRequestURL().toString());
    }

    // UserCouponResource
    private Map<String, Object> item(Map<String, Object> r, LocalDate today) {
        String target = (String) r.get("target");
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", ((Number) r.get("id")).longValue());
        m.put("code", CouponCodes.of(r));
        m.put("coupon_id", ((Number) r.get("coupon_id")).longValue());
        m.put("name", r.get("name"));
        m.put("required_point", ((Number) r.get("required_point")).intValue());
        m.put("discount_amount", ((Number) r.get("discount_amount")).intValue());
        m.put("target", target);
        m.put("target_label", describeTarget(target, productNames(r.get("pt_products"))));
        m.put("min_payment_amount", ((Number) r.get("min_payment_amount")).intValue());
        m.put("valid_until", text(r.get("valid_until")));
        m.put("issued_at", text(r.get("issued_at")));
        m.put("used_at", text(r.get("used_at")));
        m.put("revoked_at", text(r.get("revoked_at")));
        m.put("revoke_reason", r.get("revoke_reason"));
        m.put("status", r.get("revoked_at") != null ? "REVOKED" : r.get("used_at") != null ? "USED"
                : ((java.sql.Date) r.get("valid_until")).toLocalDate().isBefore(today) ? "EXPIRED" : "AVAILABLE");
        return m;
    }

    /** UserCouponController::forPayment — 결제할 상품에 쓸 수 있는 쿠폰을 앞에, 추천 하나를 표시해서 */
    @GetMapping("/api/user-coupons/for-payment")
    Map<String, Object> forPayment(@RequestParam Map<String, String> params, HttpServletRequest request) {
        Rules rules = new Rules(params, Map.of()).required("pt_product_id").integerBetween("pt_product_id", Integer.MIN_VALUE, Integer.MAX_VALUE);
        rules.validate();
        Account user = CurrentAccount.get().orElseThrow();
        long centerId = currentCenter.idOrFail(user, request.getHeader("X-Center-Id"));
        LocalDate today = LocalDate.now(Dates.SEOUL);
        Map<String, Object> product = jdbc.sql("select id, price from pt_products where center_id = :c and id = :id and deleted_at is null")
                .param("c", centerId).param("id", Long.parseLong(rules.get("pt_product_id").replaceFirst("^\\+", ""))).query().listOfRows().stream().findFirst().orElse(null);
        if (product == null) {
            throw new kr.co.prot.api.common.FailedException("결제할 상품을 찾을 수 없습니다.");
        }
        long productId = ((Number) product.get("id")).longValue();
        long price = ((Number) product.get("price")).longValue();
        List<Map<String, Object>> rows = jdbc.sql("select * from user_coupons where user_id = :u and center_id = :c and revoked_at is null and used_at is null and valid_until >= :today")
                .param("u", user.id()).param("c", centerId).param("today", today).query().listOfRows();
        Map<Long, String> rejected = new java.util.HashMap<>();
        for (Map<String, Object> r : rows) {
            rejected.put(((Number) r.get("id")).longValue(), rejectedMessage(r, productId, price));
        }
        List<Map<String, Object>> sorted = new ArrayList<>(rows);
        sorted.sort(java.util.Comparator
                .<Map<String, Object>, Boolean>comparing(r -> rejected.get(((Number) r.get("id")).longValue()) != null)
                .thenComparing(r -> -((Number) r.get("discount_amount")).longValue())
                .thenComparing(r -> text(r.get("valid_until")))
                .thenComparing(r -> ((Number) r.get("id")).longValue()));
        Long recommended = sorted.stream().map(r -> ((Number) r.get("id")).longValue()).filter(id -> rejected.get(id) == null).findFirst().orElse(null);
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : sorted) {
            long id = ((Number) r.get("id")).longValue();
            Map<String, Object> m = item(r, today);
            m.put("rejected_message", rejected.get(id));
            m.put("payment_amount", rejected.get(id) == null ? price - ((Number) r.get("discount_amount")).longValue() : null);
            m.put("is_recommended", recommended != null && recommended == id ? 1 : 0);
            items.add(m);
        }
        return ok(items);
    }

    // UserCoupon::getRejectedMessageFor (쓸 수 있는 상태의 쿠폰만 온다)
    private static String rejectedMessage(Map<String, Object> r, long productId, long price) {
        if ("PRODUCT".equals(r.get("target")) && !productIds(r.get("pt_products")).contains(productId)) {
            return "이 상품에는 사용할 수 없는 쿠폰이에요.";
        }
        long min = ((Number) r.get("min_payment_amount")).longValue();
        if (price < min) {
            return NumberFormat.getInstance(Locale.US).format(min) + "원 이상 결제할 때 사용할 수 있어요.";
        }
        if (price <= ((Number) r.get("discount_amount")).longValue()) {
            return "할인 금액이 결제 금액 이상이라 사용할 수 없어요.";
        }
        return null;
    }

    private static List<Long> productIds(Object json) {
        List<Long> ids = new ArrayList<>();
        if (json != null) {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("\"id\"\\s*:\\s*(\\d+)").matcher(json.toString());
            while (m.find()) {
                ids.add(Long.parseLong(m.group(1)));
            }
        }
        return ids;
    }

    // 쿠폰이 만들어질 때 저장해 둔 pt_products(JSON [{"id":1,"name":"..."}]) 의 상품 이름들
    private static List<String> productNames(Object json) {
        List<String> names = new ArrayList<>();
        if (json != null) {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("\"name\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"").matcher(json.toString());
            while (m.find()) {
                names.add(m.group(1).replace("\\\"", "\"").replace("\\\\", "\\"));
            }
        }
        return names;
    }

    private static String describeTarget(String target, List<String> names) {
        if (!"PRODUCT".equals(target)) {
            return TARGET_LABELS.get(target);
        }
        return names.isEmpty() ? NO_PT_PRODUCT : String.join(", ", names);
    }

    private static Map<String, Object> ok(Object data) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", data);
        body.put("message", OK);
        return body;
    }

    private static String text(Object v) {
        if (v == null) {
            return null;
        }
        if (v instanceof LocalDateTime t) {
            return t.format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        }
        return v.toString();
    }

    private static int asInt(Object v) {
        return v instanceof Boolean b ? (b ? 1 : 0) : ((Number) v).intValue();
    }
}
