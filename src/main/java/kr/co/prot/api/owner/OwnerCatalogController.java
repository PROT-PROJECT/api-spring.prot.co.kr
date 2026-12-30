package kr.co.prot.api.owner;

import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.auth.Account;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.common.Paginator;
import kr.co.prot.api.common.Rules;
import kr.co.prot.api.trainer.TrainerSummaries;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\Owner\CenterHourController, MembershipProductController, PtProductController, ExerciseController 의 index (저장·수정은 PHP) */
@RestController
public class OwnerCatalogController {

    private static final List<String> WEEKDAYS = List.of("MON", "TUE", "WED", "THU", "FRI", "SAT", "SUN", "HOLIDAY");
    private static final List<String> PARTS = List.of("LOWER", "UPPER", "CHEST", "BACK", "SHOULDER", "CORE", "FULL_BODY", "CARDIO");

    private final JdbcClient jdbc;
    private final OwnerCenter ownerCenter;
    private final TrainerSummaries trainers;

    public OwnerCatalogController(JdbcClient jdbc, OwnerCenter ownerCenter, TrainerSummaries trainers) {
        this.jdbc = jdbc;
        this.ownerCenter = ownerCenter;
        this.trainers = trainers;
    }

    @GetMapping("/api/owner/center-hours")
    Map<String, Object> hours(@RequestParam Map<String, String> params, HttpServletRequest request) {
        Rules rules = new Rules(params, Map.of("type", "유형")).required("type").in("type", List.of("OPERATION", "CONSULTATION"));
        rules.validate();
        long centerId = ownerCenter.currentOrFail(CurrentAccount.get().orElseThrow(), request.getHeader("X-Center-Id"));
        return Map.of("data", hourItems(centerId, rules.get("type")));
    }

    private List<Map<String, Object>> hourItems(long centerId, String type) {
        List<Map<String, Object>> rows = jdbc.sql("select * from center_hours where center_id = :c and type = :t order by id")
                .param("c", centerId).param("t", type).query().listOfRows();
        rows.sort((a, b) -> Integer.compare(WEEKDAYS.indexOf((String) a.get("day")), WEEKDAYS.indexOf((String) b.get("day"))));
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", ((Number) r.get("id")).longValue());
            m.put("type", r.get("type"));
            m.put("day", r.get("day"));
            m.put("start_time", r.get("start_time"));
            m.put("end_time", r.get("end_time"));
            m.put("is_closed", asInt(r.get("is_closed")));
            items.add(m);
        }
        return items;
    }

    private static final Map<String, String> DAY_LABEL = Map.of("MON", "월요일", "TUE", "화요일", "WED", "수요일", "THU", "목요일", "FRI", "금요일", "SAT", "토요일", "SUN", "일요일", "HOLIDAY", "공휴일");
    private static final java.util.regex.Pattern START = java.util.regex.Pattern.compile("^([01]\\d|2[0-3]):[0-5]\\d$");
    private static final java.util.regex.Pattern END = java.util.regex.Pattern.compile("^(?!00:00$)(([01]\\d|2[0-3]):[0-5]\\d|24:00)$");

    /** PHP Owner\CenterHourController::update — 8줄을 한 번에 저장한다 */
    @org.springframework.web.bind.annotation.PatchMapping("/api/owner/center-hours")
    Map<String, Object> updateHours(@org.springframework.web.bind.annotation.RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        Map<String, Object> in = body == null ? Map.of() : body;
        Rules rules = Rules.ofBody(in, Map.of("type", "유형")).required("type").in("type", List.of("OPERATION", "CONSULTATION"));
        Object hoursRaw = in.get("hours");
        boolean isList = hoursRaw instanceof List<?>;
        if (hoursRaw == null || (hoursRaw instanceof String str && str.isBlank())) {
            rules.addError("hours", "hours", ":attribute(을)를 입력해주세요.");
        } else {
            if (!isList) {
                rules.addErrorAlso("hours", "hours", ":attribute(은)는 배열이어야 합니다.");
            }
            if (!isList || ((List<?>) hoursRaw).size() != 8) {
                rules.addErrorAlso("hours", "hours", ":attribute(은)는 8개여야 합니다.");
            }
        }
        List<Map<String, Object>> hours = new ArrayList<>();
        if (isList) {
            for (Object o : (List<?>) hoursRaw) {
                Map<String, Object> m = new LinkedHashMap<>();
                if (o instanceof Map<?, ?> om) {
                    om.forEach((k, v) -> m.put(String.valueOf(k), v));
                }
                hours.add(m);
            }
            var dayCounts = Rules.counts(hours.stream().map(h -> h.get("day")).filter(java.util.Objects::nonNull).toList(), d -> String.valueOf(d));
            for (String field : List.of("day", "start_time", "end_time", "is_closed")) {
                for (int i = 0; i < hours.size(); i++) {
                    String key = "hours." + i + "." + field;
                    Object v = hours.get(i).get(field);
                    boolean blank = v == null || (v instanceof String sv && sv.isBlank());
                    if (blank) {
                        rules.addErrorAlso(key, key, ":attribute(을)를 입력해주세요.");
                        continue;
                    }
                    if ("is_closed".equals(field)) {
                        boolean okBool = v instanceof Boolean || (v instanceof Number n && (n.intValue() == 0 || n.intValue() == 1) && n.doubleValue() == n.intValue()) || "0".equals(v) || "1".equals(v);
                        if (!okBool) {
                            rules.addErrorAlso(key, key, ":attribute(은)는 참 또는 거짓이어야 합니다.");
                        }
                        continue;
                    }
                    boolean isString = v instanceof String;
                    if (!isString) {
                        rules.addErrorAlso(key, key, ":attribute(은)는 문자열이어야 합니다.");
                    }
                    String text = String.valueOf(v);
                    if ("day".equals(field)) {
                        if (!DAY_LABEL.containsKey(text)) {
                            rules.addErrorAlso(key, key, "선택한 :attribute(이)가 올바르지 않습니다.");
                        }
                        final String dayText = text;
                        if (dayCounts.get(dayText) > 1) {
                            rules.addErrorAlso(key, key, ":attribute에 중복된 값이 있습니다.");
                        }
                    } else if (!("start_time".equals(field) ? START : END).matcher(text).matches()) {
                        rules.addErrorAlso(key, key, ":attribute 형식이 올바르지 않습니다.");
                    }
                }
            }
        }
        rules.validate();

        long centerId = ownerCenter.currentOrFail(CurrentAccount.get().orElseThrow(), request.getHeader("X-Center-Id"));
        for (Map<String, Object> h : hours) {
            if (!closed(h) && ((String) h.get("start_time")).compareTo((String) h.get("end_time")) >= 0) {
                throw new kr.co.prot.api.common.FailedException(DAY_LABEL.get((String) h.get("day")) + " 시작 시간은 끝 시간보다 빨라야 합니다.");
            }
        }
        String type = rules.get("type");
        java.time.LocalDateTime now = java.time.LocalDateTime.now(kr.co.prot.api.common.Dates.SEOUL);
        for (Map<String, Object> h : hours) {
            Object existing = jdbc.sql("select id from center_hours where center_id = :c and type = :t and day = :d").param("c", centerId).param("t", type).param("d", h.get("day")).query(Long.class).optional().orElse(null);
            int isClosed = closed(h) ? 1 : 0;
            if (existing == null) {
                jdbc.sql("insert into center_hours (center_id, type, day, start_time, end_time, is_closed, created_at, updated_at) values (:c, :t, :d, :s, :e, :x, :now, :now)")
                        .param("c", centerId).param("t", type).param("d", h.get("day")).param("s", h.get("start_time")).param("e", h.get("end_time")).param("x", isClosed).param("now", now).update();
            } else {
                jdbc.sql("update center_hours set updated_at = if(start_time <=> :s and end_time <=> :e and is_closed <=> :x, updated_at, :now), start_time = :s, end_time = :e, is_closed = :x where id = :id")
                        .param("s", h.get("start_time")).param("e", h.get("end_time")).param("x", isClosed).param("now", now).param("id", existing).update();
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", true);
        out.put("data", hourItems(centerId, type));
        out.put("message", "성공적으로 처리되었습니다.");
        return out;
    }

    private static boolean closed(Map<String, Object> h) {
        Object v = h.get("is_closed");
        return Boolean.TRUE.equals(v) || "1".equals(String.valueOf(v)) || (v instanceof Number n && n.intValue() == 1);
    }

    @GetMapping("/api/owner/membership-products")
    Map<String, Object> membershipProducts(HttpServletRequest request) {
        long centerId = ownerCenter.currentOrFail(CurrentAccount.get().orElseThrow(), request.getHeader("X-Center-Id"));
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : jdbc.sql("select * from membership_products where center_id = :c and deleted_at is null order by `order`, id").param("c", centerId).query().listOfRows()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", ((Number) r.get("id")).longValue());
            m.put("name", r.get("name"));
            m.put("months", ((Number) r.get("months")).intValue());
            m.put("price", ((Number) r.get("price")).longValue());
            m.put("is_visible", asInt(r.get("is_visible")));
            m.put("pause_rule", kr.co.prot.api.common.PauseRule.parse(r.get("pause_rule")));
            m.put("order", ((Number) r.get("order")).longValue());
            m.put("partner_center_id", r.get("partner_center_id") == null ? null : ((Number) r.get("partner_center_id")).longValue());
            items.add(m);
        }
        return Map.of("data", items);
    }

    private Map<String, Object> ptItem(Map<String, Object> r, Map<Long, Map<String, Object>> trainerById) {
        long price = ((Number) r.get("price")).longValue();
        long count = ((Number) r.get("lesson_count")).longValue();
        long trainerId = ((Number) r.get("trainer_id")).longValue();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", ((Number) r.get("id")).longValue());
        m.put("trainer_id", trainerId);
        m.put("type", r.get("type"));
        m.put("name", r.get("name"));
        m.put("subtitle", r.get("subtitle"));
        m.put("lesson_count", count);
        m.put("lesson_minutes", ((Number) r.get("lesson_minutes")).longValue());
        m.put("price", price);
        m.put("valid_months", ((Number) r.get("valid_months")).longValue());
        m.put("valid_days", r.get("valid_days") == null ? null : ((Number) r.get("valid_days")).longValue());
        m.put("is_visible", asInt(r.get("is_visible")));
        m.put("pause_rule", kr.co.prot.api.common.PauseRule.parse(r.get("pause_rule")));
        m.put("order", ((Number) r.get("order")).longValue());
        m.put("price_per_lesson", price / count);
        Map<String, Object> t = trainerById.get(trainerId);
        if (t != null) {
            Map<String, Object> withContact = new LinkedHashMap<>();
            for (Map.Entry<String, Object> e : t.entrySet()) {
                withContact.put(e.getKey(), e.getValue());
                if ("name".equals(e.getKey())) {
                    withContact.put("contact", jdbc.sql("select contact from trainers where id = :id").param("id", trainerId).query(String.class).single());
                }
            }
            t = withContact;
        }
        m.put("trainer", t);
        return m;
    }

    // ---- 회원권 상품 쓰기 (PHP Owner\\MembershipProductController) ----

    private static final String NOT_CURRENT = "지금 센터의 상품만 수정할 수 있습니다.";

    private Rules productRules(Map<String, Object> body) {
        Rules r = membershipFields(body);
        r.integerBetween("partner_center_id", 1, Long.MAX_VALUE);
        r.validate();
        return r;
    }

    private static final String NOT_PARTNER = "같은 대표의 다른 지점만 이용 지점으로 고를 수 있습니다.";

    /** 통합 회원권의 이용 지점. 비어 있으면 null, 있으면 같은 대표의 다른 지점이어야 한다 */
    private Long partnerCenter(Rules r, long centerId) {
        if (!r.filled("partner_center_id")) {
            return null;
        }
        long partner = Long.parseLong(r.get("partner_center_id").replaceFirst("^\\+", ""));
        boolean same = jdbc.sql("select count(*) from centers p join centers c on c.owner_id = p.owner_id where p.id = :p and c.id = :c and p.id <> c.id and p.deleted_at is null")
                .param("p", partner).param("c", centerId).query(Long.class).single() > 0;
        if (!same) {
            throw new kr.co.prot.api.common.FailedException(NOT_PARTNER);
        }
        return partner;
    }

    /** 이름, 개월, 가격 검사 (오류를 던지지 않고 모아 둔다) */
    public static Rules membershipFields(Map<String, Object> body) {
        Map<String, Object> in = body == null ? Map.of() : body;
        Rules r = Rules.ofBody(in, Map.of("name", "이름", "partner_center_id", "이용 지점"));
        if (in.get("name") != null && !(in.get("name") instanceof String)) {
            r.addError("name", "이름", ":attribute(은)는 문자열이어야 합니다.");
        } else {
            r.required("name").string("name", 50);
        }
        r.required("months").integerBetween("months", 1, 999);
        r.required("price").integerBetween("price", 0L, 9999999999L);
        return r;
    }

    private Map<String, Object> membershipItem(long id) {
        Map<String, Object> r = jdbc.sql("select * from membership_products where id = :id").param("id", id).query().listOfRows().get(0);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("name", r.get("name"));
        m.put("months", ((Number) r.get("months")).intValue());
        m.put("price", ((Number) r.get("price")).longValue());
        m.put("is_visible", asInt(r.get("is_visible")));
        m.put("pause_rule", kr.co.prot.api.common.PauseRule.parse(r.get("pause_rule")));
        m.put("order", r.get("order") == null ? null : ((Number) r.get("order")).longValue());
        m.put("partner_center_id", r.get("partner_center_id") == null ? null : ((Number) r.get("partner_center_id")).longValue());
        return m;
    }

    private static Map<String, Object> done(Object data) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", data);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }

    private Map<String, Object> findMembershipProduct(String idText) {
        List<Map<String, Object>> found = idText.matches("\\d{1,18}")
                ? jdbc.sql("select * from membership_products where id = :id and deleted_at is null").param("id", Long.parseLong(idText)).query().listOfRows() : List.of();
        if (found.isEmpty()) {
            throw new kr.co.prot.api.common.ModelNotFoundException("App\\Models\\MembershipProduct", idText);
        }
        return found.get(0);
    }

    @org.springframework.web.bind.annotation.PostMapping("/api/owner/membership-products")
    Map<String, Object> membershipStore(@org.springframework.web.bind.annotation.RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        Rules r = productRules(body);
        long centerId = ownerCenter.currentOrFail(CurrentAccount.get().orElseThrow(), request.getHeader("X-Center-Id"));
        Long partner = partnerCenter(r, centerId);
        Long max = jdbc.sql("select max(`order`) from membership_products where deleted_at is null").query(Long.class).optional().orElse(null);
        long order = max == null || max == 0 ? 1 : max + 1;
        java.time.LocalDateTime now = java.time.LocalDateTime.now(kr.co.prot.api.common.Dates.SEOUL);
        jdbc.sql("insert into membership_products (center_id, name, months, price, partner_center_id, `order`, created_at, updated_at) values (:c, :n, :m, :p, :pc, :o, :now, :now)")
                .param("c", centerId).param("n", r.get("name")).param("m", Integer.parseInt(r.get("months").replaceFirst("^\\+", ""))).param("p", Long.parseLong(r.get("price").replaceFirst("^\\+", "")))
                .param("pc", partner, java.sql.Types.BIGINT).param("o", order).param("now", now).update();
        long id = jdbc.sql("select max(id) from membership_products where center_id = :c").param("c", centerId).query(Long.class).single();
        return done(membershipItem(id));
    }

    @org.springframework.web.bind.annotation.PatchMapping("/api/owner/membership-products/{id}")
    Map<String, Object> membershipUpdate(@org.springframework.web.bind.annotation.PathVariable("id") String idText, @org.springframework.web.bind.annotation.RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        Map<String, Object> product = findMembershipProduct(idText);
        Rules r = productRules(body);
        long centerId = ownerCenter.currentOrFail(CurrentAccount.get().orElseThrow(), request.getHeader("X-Center-Id"));
        if (((Number) product.get("center_id")).longValue() != centerId) {
            throw new kr.co.prot.api.common.FailedException(NOT_CURRENT);
        }
        long id = ((Number) product.get("id")).longValue();
        // 이용 지점은 키를 보냈을 때만 바꾼다 (비우려면 null 이나 빈 값을 보낸다)
        Long partner = body != null && body.containsKey("partner_center_id") ? partnerCenter(r, centerId) : (Long) (product.get("partner_center_id") == null ? null : ((Number) product.get("partner_center_id")).longValue());
        jdbc.sql("update membership_products set updated_at = if(name <=> :n and months <=> :m and price <=> :p and partner_center_id <=> :pc, updated_at, :now), name = :n, months = :m, price = :p, partner_center_id = :pc where id = :id")
                .param("n", r.get("name")).param("m", Integer.parseInt(r.get("months").replaceFirst("^\\+", ""))).param("p", Long.parseLong(r.get("price").replaceFirst("^\\+", ""))).param("pc", partner, java.sql.Types.BIGINT)
                .param("now", java.time.LocalDateTime.now(kr.co.prot.api.common.Dates.SEOUL)).param("id", id).update();
        return done(membershipItem(id));
    }

    @org.springframework.web.bind.annotation.PatchMapping("/api/owner/membership-products/{id}/visibility")
    Map<String, Object> membershipVisibility(@org.springframework.web.bind.annotation.PathVariable("id") String idText, @org.springframework.web.bind.annotation.RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        Map<String, Object> product = findMembershipProduct(idText);
        Rules r = Rules.ofBody(body, Map.of()).required("is_visible").bool("is_visible");
        r.validate();
        long centerId = ownerCenter.currentOrFail(CurrentAccount.get().orElseThrow(), request.getHeader("X-Center-Id"));
        if (((Number) product.get("center_id")).longValue() != centerId) {
            throw new kr.co.prot.api.common.FailedException(NOT_CURRENT);
        }
        long id = ((Number) product.get("id")).longValue();
        jdbc.sql("update membership_products set updated_at = if(is_visible <=> :v, updated_at, :now), is_visible = :v where id = :id")
                .param("v", r.isTrue("is_visible") ? 1 : 0).param("now", java.time.LocalDateTime.now(kr.co.prot.api.common.Dates.SEOUL)).param("id", id).update();
        return done(membershipItem(id));
    }

    /** PHP Owner\\MembershipProductController::pauseRule — 휴회 조건 (null 이면 제한 없음) */
    @org.springframework.web.bind.annotation.PatchMapping("/api/owner/membership-products/{id}/pause-rule")
    Map<String, Object> membershipPauseRule(@org.springframework.web.bind.annotation.PathVariable("id") String idText, @org.springframework.web.bind.annotation.RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        Map<String, Object> product = findMembershipProduct(idText);
        String rule = kr.co.prot.api.common.PauseRule.validate(body);
        long centerId = ownerCenter.currentOrFail(CurrentAccount.get().orElseThrow(), request.getHeader("X-Center-Id"));
        if (((Number) product.get("center_id")).longValue() != centerId) {
            throw new kr.co.prot.api.common.FailedException(NOT_CURRENT);
        }
        long id = ((Number) product.get("id")).longValue();
        jdbc.sql("update membership_products set updated_at = if(pause_rule <=> cast(:r as json), updated_at, :now), pause_rule = :r where id = :id")
                .param("r", rule).param("now", java.time.LocalDateTime.now(kr.co.prot.api.common.Dates.SEOUL)).param("id", id).update();
        return done(membershipItem(id));
    }

    @org.springframework.web.bind.annotation.PatchMapping("/api/owner/pt-products/{id}/pause-rule")
    Map<String, Object> ptPauseRule(@org.springframework.web.bind.annotation.PathVariable("id") String idText, @org.springframework.web.bind.annotation.RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        List<Map<String, Object>> found = idText.matches("\\d{1,18}")
                ? jdbc.sql("select * from pt_products where id = :id and deleted_at is null").param("id", Long.parseLong(idText)).query().listOfRows() : List.of();
        if (found.isEmpty()) {
            throw new kr.co.prot.api.common.ModelNotFoundException("App\\Models\\PtProduct", idText);
        }
        String rule = kr.co.prot.api.common.PauseRule.validate(body);
        long centerId = ownerCenter.currentOrFail(CurrentAccount.get().orElseThrow(), request.getHeader("X-Center-Id"));
        if (((Number) found.get(0).get("center_id")).longValue() != centerId) {
            throw new kr.co.prot.api.common.FailedException("자기 헬스장 상품만 고칠 수 있습니다.");
        }
        long id = ((Number) found.get(0).get("id")).longValue();
        jdbc.sql("update pt_products set updated_at = if(pause_rule <=> cast(:r as json), updated_at, :now), pause_rule = :r where id = :id")
                .param("r", rule).param("now", java.time.LocalDateTime.now(kr.co.prot.api.common.Dates.SEOUL)).param("id", id).update();
        return done(ptItemById(id));
    }

    @org.springframework.web.bind.annotation.DeleteMapping("/api/owner/membership-products/{id}")
    Map<String, Object> membershipDestroy(@org.springframework.web.bind.annotation.PathVariable("id") String idText, HttpServletRequest request) {
        Map<String, Object> product = findMembershipProduct(idText);
        long centerId = ownerCenter.currentOrFail(CurrentAccount.get().orElseThrow(), request.getHeader("X-Center-Id"));
        if (((Number) product.get("center_id")).longValue() != centerId) {
            throw new kr.co.prot.api.common.FailedException("지금 센터의 상품만 삭제할 수 있습니다.");
        }
        java.time.LocalDateTime now = java.time.LocalDateTime.now(kr.co.prot.api.common.Dates.SEOUL);
        jdbc.sql("update membership_products set deleted_at = :now, updated_at = :now where id = :id").param("now", now).param("id", ((Number) product.get("id")).longValue()).update();
        return done(null);
    }

    private Map<String, Object> ptItemById(long id) {
        Map<String, Object> r = jdbc.sql("select * from pt_products where id = :id").param("id", id).query().listOfRows().get(0);
        return ptItem(r, trainers.byIds(List.of(((Number) r.get("trainer_id")).longValue())));
    }

    private Rules ptRules(Map<String, Object> body) {
        Map<String, Object> in = body == null ? Map.of() : body;
        Rules r = Rules.ofBody(in, Map.of("name", "이름"));
        if (in.get("name") != null && !(in.get("name") instanceof String)) {
            r.addError("name", "이름", ":attribute(은)는 문자열이어야 합니다.");
        } else {
            r.required("name").string("name", 50);
        }
        r.required("lesson_count").integerBetween("lesson_count", 1, 999);
        r.required("price").integerBetween("price", 0L, Long.MAX_VALUE);
        if (r.filled("price") && (!r.get("price").matches("[0-9]+") || r.get("price").length() > 10)) {
            r.addErrorAlso("price", "price", ":attribute(은)는 10자리 이하의 숫자여야 합니다.");
        }
        kr.co.prot.api.trainerapp.TrainerCatalogController.periodRules(r, 1);
        r.required("trainer_id").integerBetween("trainer_id", Long.MIN_VALUE, Long.MAX_VALUE);
        r.validate();
        return r;
    }

    private String trainerRejected(long centerId, long trainerId) {
        Map<String, Object> t = jdbc.sql("select suspended_at from trainers where id = :id and deleted_at is null").param("id", trainerId).query().listOfRows().stream().findFirst().orElse(null);
        long working = jdbc.sql("select count(*) from center_trainers where center_id = :c and trainer_id = :t and status != 'RESIGNED'").param("c", centerId).param("t", trainerId).query(Long.class).single();
        if (t == null || working == 0) {
            return "이 헬스장 트레이너만 고를 수 있습니다.";
        }
        return t.get("suspended_at") != null ? "이용이 정지된 트레이너는 담당으로 선택할 수 없습니다." : null;
    }

    @org.springframework.web.bind.annotation.PostMapping("/api/owner/pt-products")
    Map<String, Object> ptStore(@org.springframework.web.bind.annotation.RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        Rules r = ptRules(body);
        long centerId = ownerCenter.currentOrFail(CurrentAccount.get().orElseThrow(), request.getHeader("X-Center-Id"));
        long trainerId = Long.parseLong(r.get("trainer_id").replaceFirst("^\\+", ""));
        String rejected = trainerRejected(centerId, trainerId);
        if (rejected != null) {
            throw new kr.co.prot.api.common.FailedException(rejected);
        }
        long price = Long.parseLong(r.get("price").replaceFirst("^\\+", ""));
        Long max = jdbc.sql("select max(`order`) from pt_products where deleted_at is null").query(Long.class).optional().orElse(null);
        long order = max == null || max == 0 ? 1 : max + 1;
        java.time.LocalDateTime now = java.time.LocalDateTime.now(kr.co.prot.api.common.Dates.SEOUL);
        jdbc.sql("insert into pt_products (center_id, trainer_id, type, name, lesson_count, price, valid_months, valid_days, `order`, created_at, updated_at) values (:c, :t, :type, :n, :lc, :p, :vm, :vd, :o, :now, :now)")
                .param("c", centerId).param("t", trainerId).param("type", price == 0 ? "TRIAL" : "NORMAL").param("n", r.get("name"))
                .param("lc", Integer.parseInt(r.get("lesson_count").replaceFirst("^\\+", ""))).param("p", price).param("vm", kr.co.prot.api.trainerapp.TrainerCatalogController.validMonths(r)).param("vd", kr.co.prot.api.trainerapp.TrainerCatalogController.validDays(r), java.sql.Types.INTEGER).param("o", order).param("now", now).update();
        return done(ptItemById(jdbc.sql("select max(id) from pt_products where center_id = :c").param("c", centerId).query(Long.class).single()));
    }

    @org.springframework.web.bind.annotation.PatchMapping("/api/owner/pt-products/{id}")
    Map<String, Object> ptUpdate(@org.springframework.web.bind.annotation.PathVariable("id") String idText, @org.springframework.web.bind.annotation.RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        List<Map<String, Object>> found = idText.matches("\\d{1,18}")
                ? jdbc.sql("select * from pt_products where id = :id and deleted_at is null").param("id", Long.parseLong(idText)).query().listOfRows() : List.of();
        if (found.isEmpty()) {
            throw new kr.co.prot.api.common.ModelNotFoundException("App\\Models\\PtProduct", idText);
        }
        Map<String, Object> product = found.get(0);
        Rules r = ptRules(body);
        long centerId = ownerCenter.currentOrFail(CurrentAccount.get().orElseThrow(), request.getHeader("X-Center-Id"));
        if (((Number) product.get("center_id")).longValue() != centerId) {
            throw new kr.co.prot.api.common.FailedException("자기 헬스장 상품만 고칠 수 있습니다.");
        }
        long trainerId = Long.parseLong(r.get("trainer_id").replaceFirst("^\\+", ""));
        if (trainerId != ((Number) product.get("trainer_id")).longValue()) {
            String rejected = trainerRejected(centerId, trainerId);
            if (rejected != null) {
                throw new kr.co.prot.api.common.FailedException(rejected);
            }
        }
        long price = Long.parseLong(r.get("price").replaceFirst("^\\+", ""));
        long id = ((Number) product.get("id")).longValue();
        jdbc.sql("update pt_products set updated_at = if(trainer_id <=> :t and type <=> :type and name <=> :n and lesson_count <=> :lc and price <=> :p and valid_months <=> :vm and valid_days <=> :vd, updated_at, :now), "
                + "trainer_id = :t, type = :type, name = :n, lesson_count = :lc, price = :p, valid_months = :vm, valid_days = :vd where id = :id")
                .param("t", trainerId).param("type", price == 0 ? "TRIAL" : "NORMAL").param("n", r.get("name"))
                .param("lc", Integer.parseInt(r.get("lesson_count").replaceFirst("^\\+", ""))).param("p", price).param("vm", kr.co.prot.api.trainerapp.TrainerCatalogController.validMonths(r)).param("vd", kr.co.prot.api.trainerapp.TrainerCatalogController.validDays(r), java.sql.Types.INTEGER)
                .param("now", java.time.LocalDateTime.now(kr.co.prot.api.common.Dates.SEOUL)).param("id", id).update();
        return done(ptItemById(id));
    }

    @GetMapping("/api/owner/pt-products")
    Map<String, Object> ptProducts(HttpServletRequest request) {
        long centerId = ownerCenter.currentOrFail(CurrentAccount.get().orElseThrow(), request.getHeader("X-Center-Id"));
        List<Map<String, Object>> rows = jdbc.sql("select * from pt_products where center_id = :c and deleted_at is null order by `order`, id").param("c", centerId).query().listOfRows();
        Map<Long, Map<String, Object>> trainerById = trainers.byIds(rows.stream().map(r -> ((Number) r.get("trainer_id")).longValue()).distinct().toList());
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            items.add(ptItem(r, trainerById));
        }
        return Map.of("data", items);
    }

    @GetMapping("/api/owner/exercises")
    Map<String, Object> exercises(@RequestParam Map<String, String> params, HttpServletRequest request) {
        Rules rules = new Rules(params, Map.of("per_page", "페이지 크기")).in("ownership", List.of("owned", "not_owned")).in("part", PARTS).string("word", 500)
                .integerBetween("page", 1, Integer.MAX_VALUE).integerBetween("per_page", 1, Integer.MAX_VALUE);
        rules.validate();
        long centerId = ownerCenter.currentOrFail(CurrentAccount.get().orElseThrow(), request.getHeader("X-Center-Id"));
        String search = " from exercises e where e.deleted_at is null";
        Map<String, Object> bind = new HashMap<>();
        bind.put("c", centerId);
        if (rules.filled("part")) {
            search += " and e.part = :part";
            bind.put("part", rules.get("part"));
        }
        if (rules.filled("word")) {
            search += " and (e.name like :w or e.equipment like :w)";
            bind.put("w", "%" + rules.get("word") + "%");
        }
        String owned = " and exists (select 1 from center_exercises ce where ce.exercise_id = e.id and ce.center_id = :c)";
        String where = search + ("owned".equals(rules.get("ownership")) ? owned : "not_owned".equals(rules.get("ownership")) ? " and not exists (select 1 from center_exercises ce where ce.exercise_id = e.id and ce.center_id = :c)" : "");
        int perPage = rules.filled("per_page") ? Integer.parseInt(rules.get("per_page")) : 10;
        int page = Paginator.pageOf(params.get("page"));
        long total = jdbc.sql("select count(*)" + where).params(bind).query(Long.class).single();
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : jdbc.sql("select e.*, exists (select 1 from center_exercises ce where ce.exercise_id = e.id and ce.center_id = :c) as is_owned, "
                + "(select ce.quantity from center_exercises ce where ce.exercise_id = e.id and ce.center_id = :c) as quantity" + where + " order by e.`order`, e.id limit :limit offset :offset")
                .params(bind).param("limit", perPage).param("offset", (long) (page - 1) * perPage).query().listOfRows()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", ((Number) r.get("id")).longValue());
            m.put("name", r.get("name"));
            m.put("equipment", r.get("equipment"));
            m.put("part", r.get("part"));
            m.put("order", ((Number) r.get("order")).longValue());
            m.put("is_owned", asInt(r.get("is_owned")));
            m.put("quantity", r.get("quantity") == null ? null : ((Number) r.get("quantity")).intValue());
            items.add(m);
        }
        Map<String, Object> body = Paginator.of(items, total, page, perPage, request.getRequestURL().toString());
        Map<String, Object> counts = new LinkedHashMap<>();
        counts.put("total", jdbc.sql("select count(*)" + search).params(bind).query(Long.class).single());
        counts.put("owned", jdbc.sql("select count(*)" + search + owned).params(bind).query(Long.class).single());
        counts.put("total_quantity", jdbc.sql("select coalesce(sum((select ce.quantity from center_exercises ce where ce.exercise_id = e.id and ce.center_id = :c)), 0)" + search + owned).params(bind).query(Long.class).single());
        body.put("counts", counts);
        return body;
    }

    private static int asInt(Object v) {
        return v instanceof Boolean b ? (b ? 1 : 0) : ((Number) v).intValue();
    }
}
