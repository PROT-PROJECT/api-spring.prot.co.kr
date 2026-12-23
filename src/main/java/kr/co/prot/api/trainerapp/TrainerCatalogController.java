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

    public TrainerCatalogController(JdbcClient jdbc, CenterService centers, TrainerCenter trainerCenter) {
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
        m.put("is_visible", asInt(r.get("is_visible")));
        m.put("order", ((Number) r.get("order")).longValue());
        m.put("price_per_lesson", price / count);
        return m;
    }

    // ---- 쓰기 (PHP Trainer\\PtProductController) ----

    private static final String NOT_MINE = "자기 상품만 고칠 수 있습니다.";

    private Rules productRules(Map<String, Object> body) {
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
        r.required("valid_months").integerBetween("valid_months", 1, 999);
        r.validate();
        return r;
    }

    private static int num(Rules r, String f) {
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
        jdbc.sql("insert into pt_products (center_id, trainer_id, type, name, subtitle, lesson_count, lesson_minutes, price, valid_months, `order`, created_at, updated_at) values (:c, :t, :type, :n, :sub, :lc, :lm, :p, :vm, :o, :now, :now)")
                .param("c", centerId).param("t", trainer.id()).param("type", price == 0 ? "TRIAL" : "NORMAL").param("n", r.get("name")).param("sub", r.get("subtitle"), java.sql.Types.VARCHAR)
                .param("lc", num(r, "lesson_count")).param("lm", num(r, "lesson_minutes")).param("p", price).param("vm", num(r, "valid_months")).param("o", order).param("now", now).update();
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
        jdbc.sql("update pt_products set updated_at = if(type <=> :type and name <=> :n and subtitle <=> :sub and lesson_count <=> :lc and lesson_minutes <=> :lm and price <=> :p and valid_months <=> :vm, updated_at, :now), "
                + "type = :type, name = :n, subtitle = :sub, lesson_count = :lc, lesson_minutes = :lm, price = :p, valid_months = :vm where id = :id")
                .param("type", price == 0 ? "TRIAL" : "NORMAL").param("n", r.get("name")).param("sub", r.get("subtitle"), java.sql.Types.VARCHAR)
                .param("lc", num(r, "lesson_count")).param("lm", num(r, "lesson_minutes")).param("p", price).param("vm", num(r, "valid_months"))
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

    @GetMapping("/api/trainer/center-trainers")
    Map<String, Object> centerTrainers() {
        Account trainer = CurrentAccount.get().orElseThrow();
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : jdbc.sql("select ct.* from center_trainers ct join centers c on c.id = ct.center_id and c.deleted_at is null where ct.trainer_id = :t and ct.status != 'RESIGNED' order by ct.created_at desc, ct.id desc")
                .param("t", trainer.id()).query().listOfRows()) {
            long centerId = ((Number) r.get("center_id")).longValue();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", ((Number) r.get("id")).longValue());
            m.put("center_id", centerId);
            m.put("trainer_id", trainer.id());
            m.put("status", r.get("status"));
            m.put("joined_on", Dates.plain(r.get("joined_on")));
            m.put("center", withUsable(centers.basic(centerId, null), centers.isUsable(centerId)));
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
