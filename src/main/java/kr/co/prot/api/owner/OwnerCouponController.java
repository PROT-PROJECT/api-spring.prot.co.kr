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
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\Owner\CouponController, PointController, UserCouponController 의 조회 */
@RestController
public class OwnerCouponController {

    private static final Map<String, String> TARGET_LABELS = Map.of("ALL", "전체 상품", "PT", "PT 상품", "PRODUCT", "특정 상품");
    private static final Map<String, String> REASONS = Map.of(
            "CHECK_IN", "센터 체크인", "STREAK_TWO_WEEKS", "2주 연속 출석 보너스", "STREAK_FOUR_WEEKS", "4주 연속 출석 보너스",
            "COUPON_EXCHANGE", "쿠폰 교환", "COUPON_REFUND", "쿠폰 회수 반환", "EXPIRE", "소멸", "ADJUST", "직원 조정");
    private static final Map<String, String> ATTRS = Map.of("per_page", "페이지 크기", "started_at", "시작일", "ended_at", "종료일");

    private final JdbcClient jdbc;
    private final OwnerCenter ownerCenter;
    private final kr.co.prot.api.point.PointWallet wallet;
    private final org.springframework.transaction.support.TransactionTemplate tx;

    public OwnerCouponController(JdbcClient jdbc, OwnerCenter ownerCenter, kr.co.prot.api.point.PointWallet wallet, org.springframework.transaction.support.TransactionTemplate tx) {
        this.jdbc = jdbc;
        this.ownerCenter = ownerCenter;
        this.wallet = wallet;
        this.tx = tx;
    }

    /** PHP Owner\\PointController::adjust — 회원 포인트를 직원이 더하거나 뺀다 */
    @PostMapping("/api/owner/points/adjustments")
    Map<String, Object> adjust(@RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        Map<String, Object> in = body == null ? Map.of() : body;
        Rules r = Rules.ofBody(in, Map.of("center_user_id", "회원", "point", "조정 포인트", "memo", "조정 사유"));
        r.required("center_user_id").integerBetween("center_user_id", Long.MIN_VALUE, Long.MAX_VALUE);
        r.required("point").integerBetween("point", -1000000L, 1000000L);
        if (r.filled("point") && r.get("point").matches("[+-]?\\d+") && Long.parseLong(r.get("point").replaceFirst("^\\+", "")) == 0) {
            r.addErrorAlso("point", "조정 포인트", "선택한 :attribute(이)가 올바르지 않습니다.");
        }
        if (in.get("memo") != null && !(in.get("memo") instanceof String)) {
            r.addError("memo", "조정 사유", ":attribute(은)는 문자열이어야 합니다.");
        } else {
            r.required("memo").string("memo", 100);
        }
        r.validate();
        long centerId = center(request);
        kr.co.prot.api.auth.Account owner = CurrentAccount.get().orElseThrow();
        long centerUserId = Long.parseLong(r.get("center_user_id").replaceFirst("^\\+", ""));
        List<Map<String, Object>> cu = jdbc.sql("select user_id from center_users where id = :id and center_id = :c and user_id is not null and deleted_at is null").param("id", centerUserId).param("c", centerId).query().listOfRows();
        if (cu.isEmpty()) {
            throw new FailedException("회원앱 계정과 이어진 지금 헬스장 회원만 포인트를 조정할 수 있습니다.");
        }
        long userId = ((Number) cu.get(0).get("user_id")).longValue();
        int point = Integer.parseInt(r.get("point").replaceFirst("^\\+", ""));
        Object result = tx.execute(status -> {
            jdbc.sql("select id from users where id = :u for update").param("u", userId).query().listOfRows();
            if (point > 0) {
                return (Object) wallet.earn(userId, centerId, "ADJUST", point, Map.of("memo", r.get("memo"), "owner_id", owner.id()));
            }
            long balance = wallet.balance(userId, centerId);
            if (-point > balance) {
                return "회원의 포인트 잔액(" + String.format("%,d", balance) + " P)보다 많이 뺄 수 없습니다.";
            }
            return (Object) wallet.spend(userId, centerId, "ADJUST", -point, null, owner.id(), r.get("memo"));
        });
        if (result instanceof String message) {
            throw new FailedException(message);
        }
        Map<String, Object> row = jdbc.sql("select h.*, uc.name as coupon_name, o.name as owner_name from point_histories h left join user_coupons uc on uc.id = h.user_coupon_id left join owners o on o.id = h.owner_id where h.id = :id")
                .param("id", (Long) result).query().listOfRows().get(0);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("point_history", historyItem(row));
        data.put("point_balance", wallet.balance(userId, centerId));
        return ok(data);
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
            Map<String, Object> m = resource(r, true);
            items.add(m);
        }
        return Paginator.of(items, total, page, perPage, request.getRequestURL().toString());
    }

    private Map<String, Object> resource(Map<String, Object> r, boolean counts) {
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
        if (counts) {
            m.put("issued_count", ((Number) r.get("issued_count")).intValue());
            m.put("used_count", ((Number) r.get("used_count")).intValue());
        }
        return m;
    }

    // ---- 쓰기 (PHP Owner\\CouponController store, update, updateVisibility, destroy) ----

    private static final Map<String, String> INPUT_ATTRS = Map.of("name", "쿠폰 이름", "required_point", "필요 포인트", "discount_amount", "할인 금액", "target", "쓸 수 있는 상품",
            "pt_product_ids", "상품", "min_payment_amount", "최소 결제 금액", "valid_days", "유효기간", "monthly_limit", "한 달 교환 한도", "is_visible", "노출");

    private Rules couponRules(Map<String, Object> body) {
        Map<String, Object> in = body == null ? Map.of() : body;
        Rules r = Rules.ofBody(in, INPUT_ATTRS);
        if (in.get("name") != null && !(in.get("name") instanceof String)) {
            r.addError("name", "쿠폰 이름", ":attribute(은)는 문자열이어야 합니다.");
        } else {
            r.required("name").string("name", 50);
        }
        r.required("required_point").integerBetween("required_point", 1, 1000000);
        r.required("discount_amount").integerBetween("discount_amount", 1, 10000000);
        r.required("target");
        if (in.get("target") != null && !(in.get("target") instanceof String)) {
            r.addError("target", "쓸 수 있는 상품", ":attribute(은)는 문자열이어야 합니다.");
        } else {
            r.in("target", List.of("ALL", "PT", "PRODUCT"));
        }
        Object ids = in.get("pt_product_ids");
        if (ids == null || (ids instanceof List<?> l0 && l0.isEmpty())) {
            if ("PRODUCT".equals(r.get("target"))) {
                r.addError("pt_product_ids", "상품", ":attribute(을)를 입력해주세요.");
            }
        } else if (!(ids instanceof List<?>)) {
            r.addError("pt_product_ids", "상품", ":attribute(은)는 배열이어야 합니다.");
        } else {
            List<?> list = (List<?>) ids;
            var counts = Rules.counts(list, x -> String.valueOf(x).trim());
            for (int i = 0; i < list.size(); i++) {
                String key = "pt_product_ids." + i;
                Object v = list.get(i);
                boolean isInt = v instanceof Integer || v instanceof Long || (v instanceof String sv && sv.trim().matches("[+-]?\\d+"));
                if (v == null || (v instanceof String sv2 && sv2.isBlank())) {
                    continue;
                }
                if (!isInt) {
                    r.addErrorAlso(key, key, ":attribute(은)는 정수여야 합니다.");
                }
                final String text = String.valueOf(v).trim();
                if (counts.get(text) > 1) {
                    r.addErrorAlso(key, key, ":attribute에 중복된 값이 있습니다.");
                }
            }
        }
        r.integerBetween("min_payment_amount", 0, 10000000);
        r.required("valid_days").integerBetween("valid_days", 1, 365);
        r.integerBetween("monthly_limit", 1, 100);
        r.required("is_visible").integerWithin("is_visible", Integer.MIN_VALUE, Integer.MAX_VALUE).inAlso("is_visible", List.of("0", "1"));
        r.validate();
        return r;
    }

    private static int intOf(Rules r, String field) {
        return r.filled(field) ? Integer.parseInt(r.get(field).replaceFirst("^\\+", "")) : 0;
    }

    /** 상품 쿠폰이면 고른 상품이 모두 이 센터 상품이어야 한다. 아니면 null */
    private List<Long> ptProductIds(Rules r, Map<String, Object> body, long centerId) {
        if (!"PRODUCT".equals(r.get("target"))) {
            return List.of();
        }
        List<Long> ids = new ArrayList<>();
        for (Object o : (List<?>) body.get("pt_product_ids")) {
            if (o != null && !String.valueOf(o).isBlank()) {
                Long v = Long.valueOf(String.valueOf(o).trim().replaceFirst("^\\+", ""));
                if (!ids.contains(v)) {
                    ids.add(v);
                }
            }
        }
        if (ids.isEmpty()) {
            return ids;
        }
        long count = jdbc.sql("select count(*) from pt_products where center_id = :c and deleted_at is null and id in (:ids)").param("c", centerId).param("ids", ids).query(Long.class).single();
        return count == ids.size() ? ids : null;
    }

    private void sync(long couponId, List<Long> ids, LocalDateTime now) {
        List<Long> have = jdbc.sql("select pt_product_id from coupon_pt_products where coupon_id = :c").param("c", couponId).query(Long.class).list();
        for (Long h : have) {
            if (!ids.contains(h)) {
                jdbc.sql("delete from coupon_pt_products where coupon_id = :c and pt_product_id = :p").param("c", couponId).param("p", h).update();
            }
        }
        for (Long id : ids) {
            if (!have.contains(id)) {
                jdbc.sql("insert into coupon_pt_products (coupon_id, pt_product_id) values (:c, :p)").param("c", couponId).param("p", id).update();
            }
        }
    }

    private Map<String, Object> couponResource(long id) {
        return resource(jdbc.sql("select * from coupons where id = :id").param("id", id).query().listOfRows().get(0), false);
    }

    @PostMapping("/api/owner/coupons")
    Map<String, Object> store(@RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        Rules r = couponRules(body);
        long centerId = center(request);
        List<Long> ids = ptProductIds(r, body, centerId);
        if (ids == null) {
            throw new FailedException("지금 헬스장의 PT 상품만 고를 수 있습니다.");
        }
        LocalDateTime now = LocalDateTime.now(Dates.SEOUL);
        jdbc.sql("insert into coupons (center_id, name, required_point, discount_amount, target, min_payment_amount, valid_days, monthly_limit, is_visible, created_at, updated_at) values (:c, :n, :rp, :da, :t, :mp, :vd, :ml, :v, :now, :now)")
                .param("c", centerId).param("n", r.get("name")).param("rp", intOf(r, "required_point")).param("da", intOf(r, "discount_amount")).param("t", r.get("target"))
                .param("mp", intOf(r, "min_payment_amount")).param("vd", intOf(r, "valid_days")).param("ml", r.filled("monthly_limit") ? intOf(r, "monthly_limit") : null, java.sql.Types.INTEGER)
                .param("v", intOf(r, "is_visible")).param("now", now).update();
        long couponId = jdbc.sql("select max(id) from coupons where center_id = :c").param("c", centerId).query(Long.class).single();
        sync(couponId, ids, now);
        return ok(couponResource(couponId));
    }

    private Map<String, Object> findCoupon(String idText) {
        List<Map<String, Object>> found = idText.matches("\\d{1,18}")
                ? jdbc.sql("select * from coupons where id = :id and deleted_at is null").param("id", Long.parseLong(idText)).query().listOfRows() : List.of();
        if (found.isEmpty()) {
            throw new ModelNotFoundException("App\\Models\\Coupon", idText);
        }
        return found.get(0);
    }

    @PatchMapping("/api/owner/coupons/{id}")
    Map<String, Object> update(@PathVariable("id") String idText, @RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        Map<String, Object> coupon = findCoupon(idText);
        Rules r = couponRules(body);
        long centerId = center(request);
        if (((Number) coupon.get("center_id")).longValue() != centerId) {
            throw new FailedException("자기 헬스장 쿠폰만 수정할 수 있습니다.");
        }
        List<Long> ids = ptProductIds(r, body, centerId);
        if (ids == null) {
            throw new FailedException("지금 헬스장의 PT 상품만 고를 수 있습니다.");
        }
        long id = ((Number) coupon.get("id")).longValue();
        LocalDateTime now = LocalDateTime.now(Dates.SEOUL);
        jdbc.sql("update coupons set updated_at = if(name <=> :n and required_point <=> :rp and discount_amount <=> :da and target <=> :t and min_payment_amount <=> :mp and valid_days <=> :vd and monthly_limit <=> :ml and is_visible <=> :v, updated_at, :now), "
                + "name = :n, required_point = :rp, discount_amount = :da, target = :t, min_payment_amount = :mp, valid_days = :vd, monthly_limit = :ml, is_visible = :v where id = :id")
                .param("n", r.get("name")).param("rp", intOf(r, "required_point")).param("da", intOf(r, "discount_amount")).param("t", r.get("target"))
                .param("mp", intOf(r, "min_payment_amount")).param("vd", intOf(r, "valid_days")).param("ml", r.filled("monthly_limit") ? intOf(r, "monthly_limit") : null, java.sql.Types.INTEGER)
                .param("v", intOf(r, "is_visible")).param("now", now).param("id", id).update();
        sync(id, ids, now);
        return ok(couponResource(id));
    }

    @PatchMapping("/api/owner/coupons/{id}/visibility")
    Map<String, Object> visibility(@PathVariable("id") String idText, @RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        Map<String, Object> coupon = findCoupon(idText);
        Rules r = Rules.ofBody(body, INPUT_ATTRS);
        r.required("is_visible").integerWithin("is_visible", Integer.MIN_VALUE, Integer.MAX_VALUE).inAlso("is_visible", List.of("0", "1"));
        r.validate();
        long centerId = center(request);
        if (((Number) coupon.get("center_id")).longValue() != centerId) {
            throw new FailedException("자기 헬스장 쿠폰만 수정할 수 있습니다.");
        }
        long id = ((Number) coupon.get("id")).longValue();
        jdbc.sql("update coupons set updated_at = if(is_visible <=> :v, updated_at, :now), is_visible = :v where id = :id")
                .param("v", intOf(r, "is_visible")).param("now", LocalDateTime.now(Dates.SEOUL)).param("id", id).update();
        return ok(couponResource(id));
    }

    @DeleteMapping("/api/owner/coupons/{id}")
    Map<String, Object> destroy(@PathVariable("id") String idText, HttpServletRequest request) {
        Map<String, Object> coupon = findCoupon(idText);
        long centerId = center(request);
        if (((Number) coupon.get("center_id")).longValue() != centerId) {
            throw new FailedException("자기 헬스장 쿠폰만 삭제할 수 있습니다.");
        }
        LocalDateTime now = LocalDateTime.now(Dates.SEOUL);
        jdbc.sql("update coupons set deleted_at = :now, updated_at = :now where id = :id").param("now", now).param("id", ((Number) coupon.get("id")).longValue()).update();
        return ok(null);
    }

    /** PHP Owner\\UserCouponController::revoke — 아직 쓰지 않은 쿠폰을 회수한다 */
    @org.springframework.web.bind.annotation.PatchMapping("/api/owner/user-coupons/{id}/revoke")
    Map<String, Object> revoke(@PathVariable("id") String idText, @RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        List<Map<String, Object>> found = idText.matches("\\d{1,18}")
                ? jdbc.sql("select * from user_coupons where id = :id").param("id", Long.parseLong(idText)).query().listOfRows() : List.of();
        if (found.isEmpty()) {
            throw new ModelNotFoundException("App\\Models\\UserCoupon", idText);
        }
        Map<String, Object> in = body == null ? Map.of() : body;
        Rules r = Rules.ofBody(in, Map.of("reason", "회수 사유"));
        if (in.get("reason") != null && !(in.get("reason") instanceof String)) {
            r.addError("reason", "회수 사유", ":attribute(은)는 문자열이어야 합니다.");
        } else {
            r.required("reason").string("reason", 100);
        }
        r.validate();
        long centerId = center(request);
        Map<String, Object> uc = found.get(0);
        if (((Number) uc.get("center_id")).longValue() != centerId) {
            throw new FailedException("자기 헬스장 쿠폰만 회수할 수 있습니다.");
        }
        long id = ((Number) uc.get("id")).longValue();
        LocalDate today = LocalDate.now(Dates.SEOUL);
        String rejected = tx.execute(status -> {
            Map<String, Object> locked = jdbc.sql("select * from user_coupons where id = :id for update").param("id", id).query().listOfRows().get(0);
            LocalDate validUntil = locked.get("valid_until") instanceof java.sql.Date dt ? dt.toLocalDate() : LocalDate.parse(locked.get("valid_until").toString());
            if (locked.get("revoked_at") != null || locked.get("used_at") != null || validUntil.isBefore(today)) {
                return "사용 가능한 쿠폰만 회수할 수 있습니다.";
            }
            LocalDateTime now = LocalDateTime.now(Dates.SEOUL);
            jdbc.sql("update user_coupons set revoked_at = :now, revoke_reason = :r, revoked_owner_id = :o, updated_at = :now where id = :id")
                    .param("now", now).param("r", r.get("reason")).param("o", CurrentAccount.get().orElseThrow().id()).param("id", id).update();
            // 교환에 실제로 쓴 만큼 돌려준다. 유효기간은 새로 1년. 두 번 돌려주지 않는 것은 위의 잠금과 상태 확인이 막는다
            long spent = jdbc.sql("select coalesce(-sum(point), 0) from point_histories where user_coupon_id = :id and reason = 'COUPON_EXCHANGE'")
                    .param("id", id).query(Long.class).single();
            if (spent > 0) {
                wallet.earn(((Number) locked.get("user_id")).longValue(), centerId, "COUPON_REFUND", (int) spent,
                        Map.of("user_coupon_id", id, "owner_id", CurrentAccount.get().orElseThrow().id()));
            }
            return null;
        });
        if (rejected != null) {
            throw new FailedException(rejected);
        }
        Map<String, Object> row = jdbc.sql("select uc.*, (select cu.name from center_users cu where cu.center_id = uc.center_id and cu.user_id = uc.user_id order by cu.id limit 1) as center_user_name, "
                + "p.product_name as p_name, p.amount as p_amount, p.paid_at as p_paid_at, ro.name as revoked_owner_name from user_coupons uc left join payments p on p.id = uc.payment_id left join owners ro on ro.id = uc.revoked_owner_id where uc.id = :id")
                .param("id", id).query().listOfRows().get(0);
        return ok(userCouponItem(row, today));
    }

    /** 직원 확인 뒤 사용: 대표가 회원 앱의 쿠폰 번호와 결제 금액을 확인하고 사용 처리한다 */
    @org.springframework.web.bind.annotation.PatchMapping("/api/owner/user-coupons/{id}/use")
    Map<String, Object> use(@PathVariable("id") String idText, HttpServletRequest request) {
        List<Map<String, Object>> found = idText.matches("\\d{1,18}")
                ? jdbc.sql("select * from user_coupons where id = :id").param("id", Long.parseLong(idText)).query().listOfRows() : List.of();
        if (found.isEmpty()) {
            throw new ModelNotFoundException("App\\Models\\UserCoupon", idText);
        }
        long centerId = center(request);
        Map<String, Object> uc = found.get(0);
        if (((Number) uc.get("center_id")).longValue() != centerId) {
            throw new FailedException("자기 헬스장 쿠폰만 사용 처리할 수 있습니다.");
        }
        long id = ((Number) uc.get("id")).longValue();
        LocalDate today = LocalDate.now(Dates.SEOUL);
        String rejected = tx.execute(status -> {
            Map<String, Object> locked = jdbc.sql("select * from user_coupons where id = :id for update").param("id", id).query().listOfRows().get(0);
            LocalDate validUntil = locked.get("valid_until") instanceof java.sql.Date dt ? dt.toLocalDate() : LocalDate.parse(locked.get("valid_until").toString());
            if (locked.get("revoked_at") != null) {
                return "회수된 쿠폰은 사용할 수 없습니다.";
            }
            if (locked.get("used_at") != null) {
                return "이미 사용한 쿠폰입니다.";
            }
            if (validUntil.isBefore(today)) {
                return "기간이 지난 쿠폰은 사용할 수 없습니다.";
            }
            jdbc.sql("update user_coupons set used_at = :now, updated_at = :now where id = :id").param("now", LocalDateTime.now(Dates.SEOUL).withNano(0)).param("id", id).update();
            return null;
        });
        if (rejected != null) {
            throw new FailedException(rejected);
        }
        Map<String, Object> row = jdbc.sql("select uc.*, (select cu.name from center_users cu where cu.center_id = uc.center_id and cu.user_id = uc.user_id order by cu.id limit 1) as center_user_name, "
                + "p.product_name as p_name, p.amount as p_amount, p.paid_at as p_paid_at, ro.name as revoked_owner_name from user_coupons uc left join payments p on p.id = uc.payment_id left join owners ro on ro.id = uc.revoked_owner_id where uc.id = :id")
                .param("id", id).query().listOfRows().get(0);
        return ok(userCouponItem(row, today));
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
            Map<String, Object> m = historyItem(r);
            items.add(m);
        }
        return Paginator.of(items, total, page, perPage, request.getRequestURL().toString());
    }

    private static Map<String, Object> historyItem(Map<String, Object> r) {
        String reason = (String) r.get("reason");
        String couponName = (String) r.get("coupon_name");
        int point = ((Number) r.get("point")).intValue();
        String label = switch (reason) {
            case "COUPON_EXCHANGE" -> couponName != null ? couponName + " 교환" : REASONS.get(reason);
            case "COUPON_REFUND" -> couponName != null ? couponName + " 회수 포인트 반환" : REASONS.get(reason);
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
        return m;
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
            java.util.regex.Matcher number = CODE.matcher(rules.get("word").trim());
            if (number.matches()) {
                // 쿠폰 번호(PT-월일-번호)로 찾는다
                where += " and uc.id = :codeId and date_format(uc.issued_at, '%m%d') = :codeDay";
                bind.put("codeId", Long.parseLong(number.group(2)));
                bind.put("codeDay", number.group(1));
            } else {
                where += " and uc.user_id in (select user_id from center_users where center_id = :c and name like :w)";
                bind.put("w", "%" + rules.get("word") + "%");
            }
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
            Map<String, Object> m = userCouponItem(r, today);
            items.add(m);
        }
        return Paginator.of(items, total, page, perPage, request.getRequestURL().toString());
    }

    /** 쿠폰 번호: PT-발급 월일-쿠폰 id (네 자리 이상). 회원 앱 화면에 보이고 대표가 확인한다 */
    private static final java.util.regex.Pattern CODE = java.util.regex.Pattern.compile("(?i)PT-(\\d{4})-(\\d{1,18})");

    private static Map<String, Object> userCouponItem(Map<String, Object> r, LocalDate today) {
        String target = (String) r.get("target");
        List<String> names = names(r.get("pt_products"));
        LocalDate validUntil = r.get("valid_until") instanceof java.sql.Date dt ? dt.toLocalDate() : LocalDate.parse(r.get("valid_until").toString());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", ((Number) r.get("id")).longValue());
        m.put("code", kr.co.prot.api.coupon.CouponCodes.of(r));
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
        return m;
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
