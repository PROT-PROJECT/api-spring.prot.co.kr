package kr.co.prot.api.admin;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import kr.co.prot.api.auth.Account;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.ModelNotFoundException;
import kr.co.prot.api.common.NotInSpringException;
import kr.co.prot.api.common.Rules;
import kr.co.prot.api.owner.SubscriptionBilling;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;

/** PHP Admin\CenterController 의 update, cancelSubscription, contract(계약 조건 보기, 등록, 취소), destroy 와 Admin\SubscriptionPaymentController::refund */
@RestController
public class AdminWriteCenterController {

    private static final String HAS_PEOPLE_MESSAGE = "회원이나 트레이너가 있는 센터는 삭제할 수 없습니다.";
    private static final Map<String, String> ATTRIBUTES = Map.ofEntries(
            Map.entry("name", "이름"), Map.entry("business_number", "사업자 등록번호"), Map.entry("contact", "연락처"), Map.entry("address", "주소"),
            Map.entry("latitude", "위도"), Map.entry("longitude", "경도"), Map.entry("introduction", "소개"), Map.entry("beacon_uuid", "비콘 UUID"),
            Map.entry("beacon_major", "비콘 번호"), Map.entry("monthly_price", "월 이용요금"), Map.entry("is_exempt", "결제 없이 이용"),
            Map.entry("refund_amount", "환불 금액"), Map.entry("refund_reason", "환불 사유"),
            Map.entry("usage_started_on", "이용 시작일"), Map.entry("free_months", "무상 이용 개월"), Map.entry("discount_months", "할인 개월"),
            Map.entry("discount_supply_amount", "할인 월 이용요금"), Map.entry("regular_supply_amount", "정가 월 이용요금"));

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final SubscriptionBilling billing;
    private final AdminCenterController centers;

    public AdminWriteCenterController(JdbcClient jdbc, TransactionTemplate tx, SubscriptionBilling billing, AdminCenterController centers) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.billing = billing;
        this.centers = centers;
    }

    private static Map<String, Object> ok(Object data) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", data);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }

    private long centerOrFail(String idText) {
        long id = idText.matches("\\d{1,18}") ? Long.parseLong(idText) : -1;
        if (jdbc.sql("select count(*) from centers where id = :id and deleted_at is null").param("id", id).query(Long.class).single() == 0) {
            throw new ModelNotFoundException("App\\Models\\Center", idText);
        }
        return id;
    }

    // 문자열 칸. 글자가 아닌 값은 문자열 오류, 비어 있으면 required 오류
    private static void text(Rules r, Map<String, Object> body, String field, boolean required, int max) {
        Object v = body.get(field);
        if (v != null && !(v instanceof String)) {
            r.addErrorAlso(field, ATTRIBUTES.get(field), ":attribute(은)는 문자열이어야 합니다.");
            return;
        }
        if (required) {
            r.required(field);
        }
        r.string(field, max);
    }

    @RequestMapping(value = "/api/admin/centers/{id}", method = {RequestMethod.PUT, RequestMethod.PATCH})
    Map<String, Object> update(@PathVariable("id") String idText, @RequestBody(required = false) Map<String, Object> input) {
        long centerId = centerOrFail(idText);
        Map<String, Object> body = input == null ? Map.of() : input;
        Rules r = Rules.ofBody(body, ATTRIBUTES);
        text(r, body, "name", true, 50);
        text(r, body, "business_number", true, Integer.MAX_VALUE);
        if (r.filled("business_number") && !r.hasError("business_number") && !r.get("business_number").matches("\\d{10}")) {
            r.addErrorAlso("business_number", "사업자 등록번호", ":attribute(은)는 10자리 숫자여야 합니다.");
        }
        text(r, body, "contact", false, Integer.MAX_VALUE);
        if (r.filled("contact") && !r.hasError("contact") && !r.get("contact").matches("(\\d-?){7,10}\\d")) {
            r.addErrorAlso("contact", "연락처", ":attribute 형식이 올바르지 않습니다.");
        }
        text(r, body, "address", true, 255);
        r.numericBetween("latitude", -90, 90, "-90", "90").requiredWith("latitude", "longitude");
        r.numericBetween("longitude", -180, 180, "-180", "180").requiredWith("longitude", "latitude");
        text(r, body, "introduction", false, 1000);
        text(r, body, "beacon_uuid", false, Integer.MAX_VALUE);
        r.uuid("beacon_uuid");
        r.integerWithin("beacon_major", 0, 65535);
        amount(r, "monthly_price");
        if (body.containsKey("is_exempt")) {
            r.required("is_exempt").in("is_exempt", List.of("0", "1"));
        }
        r.validate();

        Map<String, Object> row = jdbc.sql("select * from centers where id = :id").param("id", centerId).query().singleRow();
        Map<String, Object> data = new LinkedHashMap<>();
        for (String k : List.of("name", "business_number", "contact", "address", "latitude", "longitude", "introduction", "beacon_uuid", "beacon_major")) {
            if (body.containsKey(k)) {
                data.put(k, r.get(k));
            }
        }
        if (data.get("beacon_uuid") != null) {
            data.put("beacon_uuid", ((String) data.get("beacon_uuid")).toUpperCase());
        }
        if (data.get("contact") != null) {
            data.put("contact", ((String) data.get("contact")).replaceAll("[^0-9]", ""));
        }
        Object beaconUuid = data.containsKey("beacon_uuid") ? data.get("beacon_uuid") : row.get("beacon_uuid");
        Object beaconMajor = data.containsKey("beacon_major") ? data.get("beacon_major") : row.get("beacon_major");
        if (beaconMajor != null && beaconUuid == null) {
            throw new FailedException("비콘 번호는 비콘 UUID 와 같이 넣어주세요.");
        }
        if (beaconUuid != null) {
            String sql = "select count(*) from centers where id != :id and beacon_uuid = :u" + (beaconMajor != null ? " and (beacon_major is null or beacon_major = :m)" : "");
            var q = jdbc.sql(sql).param("id", centerId).param("u", beaconUuid);
            if (beaconMajor != null) {
                q = q.param("m", ((Number) (beaconMajor instanceof Number ? beaconMajor : Long.valueOf(beaconMajor.toString()))).longValue());
            }
            if (q.query(Long.class).single() > 0) {
                throw new FailedException("다른 센터가 쓰고 있는 비콘입니다.");
            }
        }

        Map<String, Object> terms = new LinkedHashMap<>();
        if (body.containsKey("monthly_price")) {
            terms.put("monthly_price", r.get("monthly_price") == null ? null : Long.parseLong(r.get("monthly_price").replaceFirst("^\\+", "")));
        }
        if (body.containsKey("is_exempt")) {
            terms.put("is_exempt", Long.parseLong(r.get("is_exempt")));
        }
        long subscriptionId = jdbc.sql("select id from center_subscriptions where center_id = :c").param("c", centerId).query(Long.class).single();
        String rejected = tx.execute(st -> {
            String message = billing.updateTerms(subscriptionId, terms);
            if (message == null) {
                saveCenter(centerId, row, data);
            }
            return message;
        });
        if (rejected != null) {
            throw new FailedException(rejected);
        }
        return ok(centers.detail(centerId));
    }

    // 바뀐 칸만 저장한다 (Eloquent 는 바뀐 칸이 없으면 updated_at 도 건드리지 않는다)
    private void saveCenter(long centerId, Map<String, Object> row, Map<String, Object> data) {
        List<String> sets = new ArrayList<>();
        Map<String, Object> params = new LinkedHashMap<>();
        data.forEach((k, v) -> {
            Object old = row.get(k);
            if (!Objects.equals(old == null ? null : old.toString(), v == null ? null : v.toString())) {
                sets.add(k + " = :" + k);
                params.put(k, v);
            }
        });
        if (sets.isEmpty()) {
            return;
        }
        var q = jdbc.sql("update centers set " + String.join(", ", sets) + ", updated_at = :now where id = :id").param("now", LocalDateTime.now(Dates.SEOUL).withNano(0)).param("id", centerId);
        for (Map.Entry<String, Object> e : params.entrySet()) {
            q = q.param(e.getKey(), e.getValue());
        }
        q.update();
    }

    // integer|min:100|max_digits:9|multiple_of:100 (월 이용요금, 계약 금액. 규칙마다 따로 검사한다). 빈 값은 부르는 쪽의 nullable, required 가 본다
    private static void amount(Rules r, String field) {
        if (!r.filled(field)) {
            return;
        }
        String v = r.get(field);
        String name = ATTRIBUTES.get(field);
        boolean integer = v.matches("[+-]?\\d+");
        if (!integer) {
            r.addErrorAlso(field, name, ":attribute(은)는 정수여야 합니다.");
        }
        if (sizeOf(v) < 100) {
            r.addErrorAlso(field, name, ":attribute(은)는 최소 100 이상이어야 합니다.");
        }
        if (!v.matches("\\d{1,9}")) {
            r.addErrorAlso(field, name, ":attribute(은)는 9자리 이하의 숫자여야 합니다.");
        }
        if (!isNumeric(v) || Double.parseDouble(v) % 100 != 0) {
            r.addErrorAlso(field, name, ":attribute(은)는 100의 배수여야 합니다.");
        }
    }

    private static boolean isNumeric(String v) {
        return v.matches("[+-]?(\\d+(\\.\\d*)?|\\.\\d+)([eE][+-]?\\d+)?");
    }

    // Laravel 의 min, between 이 보는 크기: 숫자면 그 값, 아니면 글자 수
    private static double sizeOf(String v) {
        return isNumeric(v) ? Double.parseDouble(v) : v.codePointCount(0, v.length());
    }

    // required|integer|between:min,max
    private static void months(Rules r, String field, int min, int max) {
        r.required(field);
        if (!r.filled(field)) {
            return;
        }
        String v = r.get(field);
        if (!v.matches("[+-]?\\d+")) {
            r.addErrorAlso(field, ATTRIBUTES.get(field), ":attribute(은)는 정수여야 합니다.");
        }
        if (sizeOf(v) < min || sizeOf(v) > max) {
            r.addErrorAlso(field, ATTRIBUTES.get(field), ":attribute(은)는 " + min + "에서 " + max + " 사이여야 합니다.");
        }
    }

    // required|date_format:Y-m-d|after_or_equal:2000-01-01|before_or_equal:2099-12-31
    private static void usageStartedOn(Rules r) {
        String field = "usage_started_on";
        r.required(field);
        if (!r.filled(field)) {
            return;
        }
        r.dateYmd(field);
        // 날짜 비교는 형식이 틀려도 따로 한다. PHP 는 Y-m-d 로 넘겨 읽고(2월 30일은 3월 2일), 안 되면 strtotime 으로 읽는다 (2027/01/01 은 읽힌다)
        String v = r.get(field);
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("^(\\d{1,4})-(\\d{1,2})-(\\d{1,2})$").matcher(v);
        if (!m.matches()) {
            m = java.util.regex.Pattern.compile("^(\\d{4})/(0?[1-9]|1[0-2])/(0?[1-9]|[12]\\d|3[01])$").matcher(v);
        }
        LocalDate date = m.matches()
                ? LocalDate.of(Integer.parseInt(m.group(1)), 1, 1).plusMonths(Integer.parseInt(m.group(2)) - 1L).plusDays(Integer.parseInt(m.group(3)) - 1L)
                : Rules.phpDate(v);
        if (date == null || date.isBefore(LocalDate.of(2000, 1, 1))) {
            r.addErrorAlso(field, ATTRIBUTES.get(field), ":attribute(은)는 2000-01-01보다 이후거나 같아야 합니다.");
        }
        if (date == null || date.isAfter(LocalDate.of(2099, 12, 31))) {
            r.addErrorAlso(field, ATTRIBUTES.get(field), ":attribute(은)는 2099-12-31보다 같거나 이전이어야 합니다.");
        }
    }

    // PHP CenterRequest::saveContract. 검사 순서(오류 순서)도 PHP 와 같다
    private static SubscriptionBilling.ContractTerms contractTerms(Map<String, Object> body) {
        Rules r = Rules.ofBody(body, ATTRIBUTES);
        usageStartedOn(r);
        months(r, "free_months", 0, 12);
        months(r, "discount_months", 0, 60);
        // present|nullable|required_unless:discount_months,0 — 칸이 없거나 비어서 걸리면 뒤 규칙은 보지 않는다
        String discount = "discount_supply_amount";
        String discountMonths = r.get("discount_months");
        if (!body.containsKey(discount)) {
            r.addErrorAlso(discount, ATTRIBUTES.get(discount), ":attribute(을)를 포함해야 합니다.");
        } else if (!r.filled(discount) && (discountMonths == null || !isNumeric(discountMonths) || Double.parseDouble(discountMonths) != 0)) {
            r.addErrorAlso(discount, ATTRIBUTES.get(discount), "할인 개월(이)가 0에 없으면 :attribute(을)를 입력해주세요.");
        } else {
            amount(r, discount);
        }
        r.required("regular_supply_amount");
        amount(r, "regular_supply_amount");
        r.validate();
        return new SubscriptionBilling.ContractTerms(r.get("usage_started_on"), number(r, "free_months"), number(r, "discount_months"),
                r.filled(discount) ? number(r, discount) : null, number(r, "regular_supply_amount"));
    }

    private static long number(Rules r, String field) {
        return Long.parseLong(r.get(field).replaceFirst("^\\+", ""));
    }

    private long subscriptionOf(long centerId) {
        return jdbc.sql("select id from center_subscriptions where center_id = :c").param("c", centerId).query(Long.class).single();
    }

    /** 지점의 이용요금 계약 조건. 등록한 조건이 없으면 data 가 null 이다 */
    @GetMapping("/api/admin/centers/{id}/contract")
    Map<String, Object> contract(@PathVariable("id") String idText) {
        return ok(billing.contract(centerOrFail(idText)));
    }

    /** 계약 조건 등록, 변경. 조건이 바뀌면 대표의 동의를 다시 받는다 */
    @PutMapping("/api/admin/centers/{id}/contract")
    Map<String, Object> saveContract(@PathVariable("id") String idText, @RequestBody(required = false) Map<String, Object> input) {
        long centerId = centerOrFail(idText);
        SubscriptionBilling.ContractTerms terms = contractTerms(input == null ? Map.of() : input);
        long subscriptionId = subscriptionOf(centerId);
        Account admin = CurrentAccount.get().orElseThrow();
        String rejected = tx.execute(st -> billing.registerContract(subscriptionId, terms, admin.id()));
        if (rejected != null) {
            throw new FailedException(rejected);
        }
        return ok(billing.contract(centerId));
    }

    /** 계약 조건 취소 */
    @DeleteMapping("/api/admin/centers/{id}/contract")
    Map<String, Object> deleteContract(@PathVariable("id") String idText) {
        long subscriptionId = subscriptionOf(centerOrFail(idText));
        tx.executeWithoutResult(st -> billing.cancelContract(subscriptionId));
        return ok(null);
    }

    /** 이메일이나 전화로 받은 해지 신청 접수. 결제 없이 이용하는 센터는 접수한 날 이용이 끝난다 */
    @PatchMapping("/api/admin/centers/{id}/subscription/cancel")
    Map<String, Object> cancelSubscription(@PathVariable("id") String idText) {
        long centerId = centerOrFail(idText);
        long subscriptionId = jdbc.sql("select id from center_subscriptions where center_id = :c").param("c", centerId).query(Long.class).single();
        String rejected = tx.execute(st -> billing.cancel(subscriptionId, true));
        if (rejected != null) {
            throw new FailedException(rejected);
        }
        return ok(centers.detail(centerId));
    }

    /** 센터 일괄 삭제 (soft delete). 회원이나 소속 트레이너가 있는 센터, 이용요금을 결제하고 있는 센터가 하나라도 있으면 하나도 지우지 않는다 */
    @DeleteMapping("/api/admin/centers")
    Map<String, Object> destroy(@RequestBody(required = false) Map<String, Object> body) {
        List<Long> ids = AdminCatalogController.validateIds(body);
        String rejected = tx.execute(st -> {
            List<Map<String, Object>> subs = jdbc.sql("select * from center_subscriptions where center_id in (:ids) order by id for update").param("ids", ids).query().listOfRows();
            List<Map<String, Object>> found = jdbc.sql("select id, owner_id from centers where id in (:ids) and deleted_at is null order by id for update").param("ids", ids).query().listOfRows();
            List<Long> centerIds = found.stream().map(c -> ((Number) c.get("id")).longValue()).toList();
            if (!centerIds.isEmpty()) {
                boolean hasPeople = jdbc.sql("select count(*) from center_users where center_id in (:c) and deleted_at is null").param("c", centerIds).query(Long.class).single() > 0
                        || jdbc.sql("select count(*) from center_trainers where center_id in (:c) and status != 'RESIGNED'").param("c", centerIds).query(Long.class).single() > 0;
                if (hasPeople) {
                    return HAS_PEOPLE_MESSAGE;
                }
            }
            if (!subs.stream().allMatch(billing::isDeletable)) {
                return SubscriptionBilling.CENTER_NOT_DELETABLE_MESSAGE;
            }
            subs.forEach(billing::stopBilling);
            LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
            for (Map<String, Object> c : found) {
                long id = ((Number) c.get("id")).longValue();
                jdbc.sql("update centers set beacon_uuid = null, beacon_major = null, deleted_at = :now, updated_at = :now where id = :id").param("now", now).param("id", id).update();
            }
            if (!centerIds.isEmpty()) {
                List<Long> ownerIds = found.stream().map(c -> ((Number) c.get("owner_id")).longValue()).distinct().toList();
                List<Map<String, Object>> owners = jdbc.sql("select id, center_id from owners where center_id in (:c) and id in (:o) and deleted_at is null order by id").param("c", centerIds).param("o", ownerIds).query().listOfRows();
                for (Map<String, Object> o : owners) {
                    long ownerId = ((Number) o.get("id")).longValue();
                    Long next = jdbc.sql("select min(id) from centers where owner_id = :o and deleted_at is null").param("o", ownerId).query((rs, n) -> rs.getObject(1) == null ? null : rs.getLong(1)).list().get(0);
                    Long current = o.get("center_id") == null ? null : ((Number) o.get("center_id")).longValue();
                    if (!Objects.equals(next, current)) {
                        jdbc.sql("update owners set center_id = :c, updated_at = :now where id = :id").param("c", next).param("now", now).param("id", ownerId).update();
                    }
                }
            }
            return null;
        });
        if (rejected != null) {
            throw new FailedException(rejected);
        }
        return ok(null);
    }

    /** 이용요금 환불. 환불할 수 있는 결제는 토스페이먼츠 결제 취소가 필요해 PHP 가 한다 (쓰기 전에 501) */
    @PatchMapping("/api/admin/subscription-payments/{id}/refund")
    Map<String, Object> refund(@PathVariable("id") String idText, @RequestBody(required = false) Map<String, Object> input) {
        long id = idText.matches("\\d{1,18}") ? Long.parseLong(idText) : -1;
        List<Map<String, Object>> found = jdbc.sql("select * from subscription_payments where id = :id").param("id", id).query().listOfRows();
        if (found.isEmpty()) {
            throw new ModelNotFoundException("App\\Models\\SubscriptionPayment", idText);
        }
        Map<String, Object> body = input == null ? Map.of() : input;
        Rules r = Rules.ofBody(body, ATTRIBUTES);
        refundAmount(r);
        Object reason = body.get("refund_reason");
        if (reason != null && !(reason instanceof String)) {
            r.addErrorAlso("refund_reason", "환불 사유", ":attribute(은)는 문자열이어야 합니다.");
        } else {
            r.required("refund_reason").string("refund_reason", 200);
        }
        r.validate();
        long amount = Long.parseLong(r.get("refund_amount").replaceFirst("^\\+", ""));
        String rejected = tx.execute(st -> {
            Map<String, Object> p = jdbc.sql("select * from subscription_payments where id = :id for update").param("id", found.get(0).get("id")).query().singleRow();
            String status = (String) p.get("status");
            if (!"PAID".equals(status)) {
                return "REFUNDED".equals(status) ? "이미 환불한 결제입니다." : "결제가 완료된 이용요금만 환불할 수 있습니다.";
            }
            if (amount > ((Number) p.get("amount")).longValue()) {
                return "환불 금액은 결제 금액보다 클 수 없습니다.";
            }
            throw new NotInSpringException("토스페이먼츠 이용요금 결제 취소가 아직 Spring 에 없습니다: payment=" + id);
        });
        throw new FailedException(rejected);
    }

    // refund_amount: required|integer|min:1|max_digits:10
    private static void refundAmount(Rules r) {
        r.required("refund_amount");
        if (!r.filled("refund_amount")) {
            return;
        }
        String v = r.get("refund_amount");
        String name = "환불 금액";
        boolean integer = v.matches("[+-]?\\d+");
        if (!integer) {
            r.addErrorAlso("refund_amount", name, ":attribute(은)는 정수여야 합니다.");
        }
        double size = integer ? Double.parseDouble(v) : v.codePointCount(0, v.length());
        if (size < 1) {
            r.addErrorAlso("refund_amount", name, ":attribute(은)는 최소 1 이상이어야 합니다.");
        }
        if (!v.matches("\\d{1,10}")) {
            r.addErrorAlso("refund_amount", name, ":attribute(은)는 10자리 이하의 숫자여야 합니다.");
        }
    }
}
