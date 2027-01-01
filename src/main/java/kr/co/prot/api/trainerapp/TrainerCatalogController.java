package kr.co.prot.api.trainerapp;

import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.auth.Account;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.center.CenterService;
import kr.co.prot.api.common.Dates;
import org.springframework.jdbc.core.simple.JdbcClient;
import java.time.LocalDateTime;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.ModelNotFoundException;
import kr.co.prot.api.common.Rules;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\Trainer\PtProductController::index, CenterTrainerController::index — 내 PT 상품과 내 근무 센터 (등록, 수정, 추가는 PHP) */
@RestController
public class TrainerCatalogController {

    private final JdbcClient jdbc;
    private final CenterService centers;
    private final TrainerCenter trainerCenter;
    private final kr.co.prot.api.trainer.CenterTrainerService membership;
    private final org.springframework.transaction.support.TransactionTemplate tx;

    private final kr.co.prot.api.auth.RateCounter counter;

    public TrainerCatalogController(JdbcClient jdbc, CenterService centers, TrainerCenter trainerCenter, kr.co.prot.api.trainer.CenterTrainerService membership, org.springframework.transaction.support.TransactionTemplate tx, kr.co.prot.api.auth.RateCounter counter) {
        this.counter = counter;
        this.membership = membership;
        this.tx = tx;
        this.jdbc = jdbc;
        this.centers = centers;
        this.trainerCenter = trainerCenter;
    }

    @GetMapping("/api/trainer/pt-products")
    Map<String, Object> ptProducts(HttpServletRequest request) {
        Account trainer = CurrentAccount.get().orElseThrow();
        long centerId = trainerCenter.currentOrFail(trainer, request.getHeader("X-Center-Id"));
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : jdbc.sql("select * from pt_products where center_id = :c and trainer_id = :t and deleted_at is null order by `order`, id")
                .param("c", centerId).param("t", trainer.id()).query().listOfRows()) {
            Map<String, Object> m = item(r);
            items.add(m);
        }
        return ok(items);
    }

    private Map<String, Object> item(Map<String, Object> r) {
        long price = ((Number) r.get("price")).longValue();
        long count = ((Number) r.get("lesson_count")).longValue();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", ((Number) r.get("id")).longValue());
        m.put("trainer_id", ((Number) r.get("trainer_id")).longValue());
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
        return m;
    }

    // ---- 쓰기 (PHP Trainer\\PtProductController) ----

    private static final String NOT_MINE = "자기 상품만 고칠 수 있습니다.";

    private Rules productRules(Map<String, Object> body) {
        Rules r = ptFields(body, 1);
        r.validate();
        return r;
    }

    /** PT 상품 입력 검사 (오류를 던지지 않고 모아 둔다) */
    public static Rules ptFields(Map<String, Object> body, int minMonths) {
        Map<String, Object> in = body == null ? Map.of() : body;
        Rules r = Rules.ofBody(in, Map.of("name", "이름"));
        for (String f : List.of("name", "subtitle")) {
            if (in.get(f) != null && !(in.get(f) instanceof String)) {
                r.addError(f, "name".equals(f) ? "이름" : f, ":attribute(은)는 문자열이어야 합니다.");
            }
        }
        if (!(in.get("name") != null && !(in.get("name") instanceof String))) {
            r.required("name").string("name", 50);
        }
        if (!(in.get("subtitle") != null && !(in.get("subtitle") instanceof String))) {
            r.string("subtitle", 50);
        }
        r.required("lesson_count").integerBetween("lesson_count", 1, 999);
        r.required("lesson_minutes").integerBetween("lesson_minutes", 1, 999);
        r.required("price").integerBetween("price", 0L, Long.MAX_VALUE);
        if (r.filled("price") && (!r.get("price").matches("[0-9]+") || r.get("price").length() > 10)) {
            r.addErrorAlso("price", "price", ":attribute(은)는 10자리 이하의 숫자여야 합니다.");
        }
        periodRules(r, minMonths);
        return r;
    }

    /** 기간 입력. valid_days 를 보내면 일수 상품(0 은 기간 없음), 없으면 개월 상품 */
    public static void periodRules(Rules r, int minMonths) {
        r.integerBetween("valid_days", 0, 3650);
        r.requiredWithout("valid_months", "valid_days").integerBetween("valid_months", minMonths, 999);
    }

    /** 저장할 valid_days (개월 상품이면 null) */
    public static Integer validDays(Rules r) {
        return r.filled("valid_days") ? num(r, "valid_days") : null;
    }

    public static int validMonths(Rules r) {
        return r.filled("valid_days") ? 0 : num(r, "valid_months");
    }

    public static int num(Rules r, String f) {
        return Integer.parseInt(r.get(f).replaceFirst("^\\+", ""));
    }

    private Map<String, Object> itemById(long id) {
        return item(jdbc.sql("select * from pt_products where id = :id").param("id", id).query().listOfRows().get(0));
    }

    private static Map<String, Object> done(Object data) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", data);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }

    private Map<String, Object> mine(String idText, long centerId, long trainerId) {
        List<Map<String, Object>> found = idText.matches("\\d{1,18}")
                ? jdbc.sql("select * from pt_products where id = :id and deleted_at is null").param("id", Long.parseLong(idText)).query().listOfRows() : List.of();
        if (found.isEmpty()) {
            throw new ModelNotFoundException("App\\Models\\PtProduct", idText);
        }
        return found.get(0);
    }

    private void requireMine(Map<String, Object> product, long centerId, long trainerId) {
        if (((Number) product.get("trainer_id")).longValue() != trainerId || ((Number) product.get("center_id")).longValue() != centerId) {
            throw new FailedException(NOT_MINE);
        }
    }

    @PostMapping("/api/trainer/pt-products")
    Map<String, Object> store(@RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        Rules r = productRules(body);
        Account trainer = CurrentAccount.get().orElseThrow();
        long centerId = trainerCenter.currentOrFail(trainer, request.getHeader("X-Center-Id"));
        long price = Long.parseLong(r.get("price"));
        Long max = jdbc.sql("select max(`order`) from pt_products where deleted_at is null").query(Long.class).optional().orElse(null);
        long order = max == null || max == 0 ? 1 : max + 1;
        LocalDateTime now = LocalDateTime.now(Dates.SEOUL);
        jdbc.sql("insert into pt_products (center_id, trainer_id, type, name, subtitle, lesson_count, lesson_minutes, price, valid_months, valid_days, `order`, created_at, updated_at) values (:c, :t, :type, :n, :sub, :lc, :lm, :p, :vm, :vd, :o, :now, :now)")
                .param("c", centerId).param("t", trainer.id()).param("type", price == 0 ? "TRIAL" : "NORMAL").param("n", r.get("name")).param("sub", r.get("subtitle"), java.sql.Types.VARCHAR)
                .param("lc", num(r, "lesson_count")).param("lm", num(r, "lesson_minutes")).param("p", price).param("vm", validMonths(r)).param("vd", validDays(r), java.sql.Types.INTEGER).param("o", order).param("now", now).update();
        return done(itemById(jdbc.sql("select max(id) from pt_products where center_id = :c and trainer_id = :t").param("c", centerId).param("t", trainer.id()).query(Long.class).single()));
    }

    @PatchMapping("/api/trainer/pt-products/{id}")
    Map<String, Object> update(@PathVariable("id") String idText, @RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        Account trainer = CurrentAccount.get().orElseThrow();
        Map<String, Object> product = mine(idText, 0, trainer.id());
        Rules r = productRules(body);
        long centerId = trainerCenter.currentOrFail(trainer, request.getHeader("X-Center-Id"));
        requireMine(product, centerId, trainer.id());
        long price = Long.parseLong(r.get("price"));
        long id = ((Number) product.get("id")).longValue();
        jdbc.sql("update pt_products set updated_at = if(type <=> :type and name <=> :n and subtitle <=> :sub and lesson_count <=> :lc and lesson_minutes <=> :lm and price <=> :p and valid_months <=> :vm and valid_days <=> :vd, updated_at, :now), "
                + "type = :type, name = :n, subtitle = :sub, lesson_count = :lc, lesson_minutes = :lm, price = :p, valid_months = :vm, valid_days = :vd where id = :id")
                .param("type", price == 0 ? "TRIAL" : "NORMAL").param("n", r.get("name")).param("sub", r.get("subtitle"), java.sql.Types.VARCHAR)
                .param("lc", num(r, "lesson_count")).param("lm", num(r, "lesson_minutes")).param("p", price).param("vm", validMonths(r)).param("vd", validDays(r), java.sql.Types.INTEGER)
                .param("now", LocalDateTime.now(Dates.SEOUL)).param("id", id).update();
        return done(itemById(id));
    }

    @PatchMapping("/api/trainer/pt-products/{id}/visibility")
    Map<String, Object> visibility(@PathVariable("id") String idText, @RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        Account trainer = CurrentAccount.get().orElseThrow();
        Map<String, Object> product = mine(idText, 0, trainer.id());
        Rules r = Rules.ofBody(body, Map.of()).required("is_visible").bool("is_visible");
        r.validate();
        long centerId = trainerCenter.currentOrFail(trainer, request.getHeader("X-Center-Id"));
        requireMine(product, centerId, trainer.id());
        long id = ((Number) product.get("id")).longValue();
        jdbc.sql("update pt_products set updated_at = if(is_visible <=> :v, updated_at, :now), is_visible = :v where id = :id")
                .param("v", r.isTrue("is_visible") ? 1 : 0).param("now", LocalDateTime.now(Dates.SEOUL)).param("id", id).update();
        return done(itemById(id));
    }

    @DeleteMapping("/api/trainer/pt-products/{id}")
    Map<String, Object> destroy(@PathVariable("id") String idText, HttpServletRequest request) {
        Account trainer = CurrentAccount.get().orElseThrow();
        Map<String, Object> product = mine(idText, 0, trainer.id());
        long centerId = trainerCenter.currentOrFail(trainer, request.getHeader("X-Center-Id"));
        requireMine(product, centerId, trainer.id());
        LocalDateTime now = LocalDateTime.now(Dates.SEOUL);
        jdbc.sql("update pt_products set deleted_at = :now, updated_at = :now where id = :id").param("now", now).param("id", ((Number) product.get("id")).longValue()).update();
        return done(null);
    }

    private Map<String, Object> centerTrainerItem(Map<String, Object> r) {
        long centerId = ((Number) r.get("center_id")).longValue();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", ((Number) r.get("id")).longValue());
        m.put("center_id", centerId);
        m.put("trainer_id", ((Number) r.get("trainer_id")).longValue());
        m.put("status", r.get("status"));
        m.put("joined_on", Dates.plain(r.get("joined_on")));
        m.put("center", withUsable(centers.basic(centerId, null), centers.isUsable(centerId)));
        return m;
    }

    private static final String INVITE_EXPIRED = "초대 코드가 만료됐어요. 헬스장 대표에게 새 코드를 요청해 주세요.";

    /** PHP Trainer\\CenterTrainerController::store — 헬스장 코드로 근무 센터를 더한다 */
    @PostMapping("/api/trainer/center-trainers")
    Map<String, Object> joinCenter(@RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        Map<String, Object> in = body == null ? Map.of() : body;
        Rules r = Rules.ofBody(in, Map.of("code", "인증번호", "center_id", "헬스장"));
        if (in.get("code") != null && !(in.get("code") instanceof String)) {
            r.addError("code", "인증번호", ":attribute(은)는 문자열이어야 합니다.");
        } else {
            r.required("code");
            if (r.filled("code") && r.get("code").codePointCount(0, r.get("code").length()) != 5) {
                r.addError("code", "인증번호", ":attribute(은)는 5자여야 합니다.");
            }
        }
        r.integerBetween("center_id", Long.MIN_VALUE, Long.MAX_VALUE);
        r.validate();
        Account trainer = CurrentAccount.get().orElseThrow();
        if (!counter.tryCode("trainer:" + trainer.id(), kr.co.prot.api.auth.AuthThrottle.clientIp(request))) {
            throw new FailedException("잠시 후 다시 시도해주세요.");
        }
        String code = r.get("code").toUpperCase().replaceAll("[^A-Z0-9]", "");
        // 초대 코드를 발급하기 전의 센터는 헬스장 코드로 받는다 (PHP Center::findByTrainerInviteCode)
        List<Map<String, Object>> found = jdbc.sql("select id from centers where deleted_at is null and (trainer_invite_code = :c or (trainer_invite_code is null and code = :c)) order by trainer_invite_code is null").param("c", code).query().listOfRows();
        if (found.isEmpty()) {
            boolean replaced = jdbc.sql("select count(*) from centers where deleted_at is null and (trainer_invite_previous_code = :c or (trainer_invite_code is not null and code = :c))").param("c", code).query(Long.class).single() > 0;
            throw new FailedException(replaced ? INVITE_EXPIRED : "헬스장 코드를 다시 확인해주세요.");
        }
        long centerId = ((Number) found.get(0).get("id")).longValue();
        if (r.filled("center_id") && centerId != Long.parseLong(r.get("center_id").replaceFirst("^\\+", ""))) {
            throw new FailedException("선택하신 헬스장의 가입 코드가 아닙니다.");
        }
        if (!centers.isUsable(centerId)) {
            throw new FailedException("지금 이용할 수 없는 헬스장입니다.");
        }
        // PHP Center::isTrainerInviteExpired — 초대 기간은 7일. 값이 없으면 센터를 만든 날부터 센다
        if (jdbc.sql("select coalesce(coalesce(trainer_invite_expires_at, date_add(created_at, interval 7 day)) < :now, 0) from centers where id = :id")
                .param("now", LocalDateTime.now(Dates.SEOUL)).param("id", centerId).query(Integer.class).single() == 1) {
            throw new FailedException(INVITE_EXPIRED);
        }
        boolean agreed = in.get("agrees") instanceof Map<?, ?> m && kr.co.prot.api.common.LaravelBool.of(m.get("third_party"));
        String header = request.getHeader("X-Client-Platform");
        String platform = header != null && List.of("IOS", "ANDROID", "WEB").contains(header) ? header : null;
        Object result = tx.execute(status -> {
            jdbc.sql("select id from trainers where id = :id for update").param("id", trainer.id()).query().listOfRows();
            List<Map<String, Object>> locked = jdbc.sql("select coalesce(trainer_invite_code, code) as valid_code, coalesce(coalesce(trainer_invite_expires_at, date_add(created_at, interval 7 day)) < :now, 0) as expired "
                    + "from centers where id = :id and deleted_at is null for update").param("now", LocalDateTime.now(Dates.SEOUL)).param("id", centerId).query().listOfRows();
            if (locked.isEmpty()) {
                return "헬스장을 찾을 수 없습니다.";
            }
            // 코드를 확인한 뒤 대표가 새 코드를 발급했으면 받지 않는다
            if (!code.equalsIgnoreCase((String) locked.get(0).get("valid_code")) || ((Number) locked.get(0).get("expired")).intValue() == 1) {
                return INVITE_EXPIRED;
            }
            List<Map<String, Object>> existing = jdbc.sql("select status from center_trainers where center_id = :c and trainer_id = :t").param("c", centerId).param("t", trainer.id()).query().listOfRows();
            if (!existing.isEmpty()) {
                return "RESIGNED".equals(existing.get(0).get("status")) ? "퇴사 처리된 헬스장입니다. 대표님께 문의해주세요." : "이미 근무 중인 헬스장입니다.";
            }
            // 소속을 등록하려면 그 지점에 개인정보를 제공하는 데 동의해야 한다
            if (!agreed) {
                return "헬스장에 개인정보를 제공하는 데 동의해주세요.";
            }
            LocalDateTime now = LocalDateTime.now(Dates.SEOUL);
            jdbc.sql("insert into consent_records (account_type, account_id, document, version, center_id, platform, agreed_at, created_at, updated_at) values ('trainer', :u, 'CENTER_THIRD_PARTY', :v, :c, :p, :now, :now, :now)")
                    .param("u", trainer.id()).param("v", kr.co.prot.api.common.ConsentVersions.of("CENTER_THIRD_PARTY")).param("c", centerId).param("p", platform, java.sql.Types.VARCHAR).param("now", now).update();
            jdbc.sql("insert into center_trainers (center_id, trainer_id, status, joined_on, created_at, updated_at) values (:c, :t, 'ACTIVE', :d, :now, :now)")
                    .param("c", centerId).param("t", trainer.id()).param("d", now.toLocalDate()).param("now", now).update();
            membership.reassignCurrentCenter(trainer.id());
            return (Object) jdbc.sql("select * from center_trainers where center_id = :c and trainer_id = :t").param("c", centerId).param("t", trainer.id()).query().listOfRows().get(0);
        });
        if (result instanceof String message) {
            throw new FailedException(message);
        }
        @SuppressWarnings("unchecked") Map<String, Object> row = (Map<String, Object>) result;
        return done(centerTrainerItem(row));
    }

    /** PHP Trainer\\CenterTrainerController::destroy — 내 근무 센터를 지운다 */
    @DeleteMapping("/api/trainer/center-trainers/{id}")
    Map<String, Object> leaveCenter(@PathVariable("id") String idText) {
        Account trainer = CurrentAccount.get().orElseThrow();
        List<Map<String, Object>> found = idText.matches("\\d{1,18}")
                ? jdbc.sql("select * from center_trainers where id = :id").param("id", Long.parseLong(idText)).query().listOfRows() : List.of();
        if (found.isEmpty()) {
            throw new ModelNotFoundException("App\\Models\\CenterTrainer", idText);
        }
        Map<String, Object> ct = found.get(0);
        String notMine = "내 근무 센터만 삭제할 수 있습니다.";
        if (((Number) ct.get("trainer_id")).longValue() != trainer.id()) {
            throw new FailedException(notMine);
        }
        long id = ((Number) ct.get("id")).longValue();
        long centerId = ((Number) ct.get("center_id")).longValue();
        String message = tx.execute(status -> {
            jdbc.sql("select id from trainers where id = :id for update").param("id", trainer.id()).query().listOfRows();
            Map<String, Object> fresh = membership.row(id);
            if (fresh == null) {
                throw new ModelNotFoundException("App\\Models\\CenterTrainer", idText);
            }
            if ("RESIGNED".equals(fresh.get("status"))) {
                return notMine;
            }
            boolean usable = centers.isUsable(centerId);
            if (usable && membership.hasUnfinishedLesson(centerId, trainer.id())) {
                return "예정된 수업이 있는 헬스장은 삭제할 수 없습니다.";
            }
            if (usable && membership.hasAwaitingBooking(centerId, trainer.id())) {
                return "대기 중인 예약 신청이 있는 헬스장은 삭제할 수 없습니다.";
            }
            jdbc.sql("delete from center_trainers where id = :id").param("id", id).update();
            // 그 센터 제3자 제공 동의는 철회로 남긴다
            jdbc.sql("update consent_records set withdrawn_at = :now, updated_at = :now where account_type = 'trainer' and account_id = :t and document = 'CENTER_THIRD_PARTY' and center_id = :c and withdrawn_at is null")
                    .param("now", java.time.LocalDateTime.now(kr.co.prot.api.common.Dates.SEOUL).withNano(0)).param("t", trainer.id()).param("c", centerId).update();
            membership.reassignCurrentCenter(trainer.id());
            return null;
        });
        if (message != null) {
            throw new FailedException(message);
        }
        return done(null);
    }

    /** PHP Trainer\CenterTrainerController::withdrawConsent — 지점 개인정보 제공 동의 철회는 그 지점의 퇴사로 처리한다. 이미 퇴사한 소속은 철회만 남긴다 */
    @PostMapping("/api/trainer/centers/{centerId}/withdraw-consent")
    Map<String, Object> withdrawCenterConsent(@PathVariable("centerId") String idText) {
        Account trainer = CurrentAccount.get().orElseThrow();
        String notMine = "소속된 헬스장이 아닙니다.";
        if (!idText.matches("\\d{1,18}")) {
            throw new FailedException(notMine);
        }
        long centerId = Long.parseLong(idText);
        String message = tx.execute(status -> {
            jdbc.sql("select id from trainers where id = :id for update").param("id", trainer.id()).query().listOfRows();
            List<Map<String, Object>> rows = jdbc.sql("select * from center_trainers where center_id = :c and trainer_id = :t order by id limit 1")
                    .param("c", centerId).param("t", trainer.id()).query().listOfRows();
            if (rows.isEmpty()) {
                return notMine;
            }
            java.time.LocalDateTime now = java.time.LocalDateTime.now(kr.co.prot.api.common.Dates.SEOUL).withNano(0);
            if (!"RESIGNED".equals(rows.get(0).get("status"))) {
                // 이용이 끝난 센터는 수업을 끝내거나 신청에 답할 수 없어 막지 않는다 (근무 센터 삭제와 같다)
                if (centers.isUsable(centerId)) {
                    if (membership.hasUnfinishedLesson(centerId, trainer.id())) {
                        return "예정된 수업이 있어 철회할 수 없어요. 수업을 먼저 정리해 주세요.";
                    }
                    if (membership.hasAwaitingBooking(centerId, trainer.id())) {
                        return "대기 중인 예약 신청이 있어 철회할 수 없어요. 신청에 먼저 답해 주세요.";
                    }
                }
            }
            // 지점 동의 기록이 없는 예전 소속도 되돌리지 못하게 소속 행에도 남긴다
            jdbc.sql("update center_trainers set status = 'RESIGNED', consent_withdrawn_at = :now, updated_at = :now where id = :id").param("now", now).param("id", rows.get(0).get("id")).update();
            jdbc.sql("update consent_records set withdrawn_at = :now, updated_at = :now where account_type = 'trainer' and account_id = :t and document = 'CENTER_THIRD_PARTY' and center_id = :c and withdrawn_at is null")
                    .param("now", now).param("t", trainer.id()).param("c", centerId).update();
            membership.reassignCurrentCenter(trainer.id());
            return null;
        });
        if (message != null) {
            throw new FailedException(message);
        }
        return done(null);
    }

    @GetMapping("/api/trainer/center-trainers")
    Map<String, Object> centerTrainers() {
        Account trainer = CurrentAccount.get().orElseThrow();
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : jdbc.sql("select ct.* from center_trainers ct join centers c on c.id = ct.center_id and c.deleted_at is null where ct.trainer_id = :t and ct.status != 'RESIGNED' order by ct.created_at desc, ct.id desc")
                .param("t", trainer.id()).query().listOfRows()) {
            Map<String, Object> m = centerTrainerItem(r);
            items.add(m);
        }
        return ok(items);
    }

    // CenterResource: is_usable 은 photo_imgs 와 distance 사이
    private static Map<String, Object> withUsable(Map<String, Object> center, boolean usable) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : center.entrySet()) {
            if ("distance".equals(e.getKey())) {
                out.put("is_usable", usable ? 1 : 0);
            }
            out.put(e.getKey(), e.getValue());
        }
        return out;
    }

    private static Map<String, Object> ok(Object data) {
        return Map.of("data", data);
    }

    private static int asInt(Object v) {
        return v instanceof Boolean b ? (b ? 1 : 0) : ((Number) v).intValue();
    }
}
