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
        List<Map<String, Object>> rows = jdbc.sql("select * from center_hours where center_id = :c and type = :t order by id")
                .param("c", centerId).param("t", rules.get("type")).query().listOfRows();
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
        return Map.of("data", items);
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
            m.put("order", ((Number) r.get("order")).longValue());
            items.add(m);
        }
        return Map.of("data", items);
    }

    @GetMapping("/api/owner/pt-products")
    Map<String, Object> ptProducts(HttpServletRequest request) {
        long centerId = ownerCenter.currentOrFail(CurrentAccount.get().orElseThrow(), request.getHeader("X-Center-Id"));
        List<Map<String, Object>> rows = jdbc.sql("select * from pt_products where center_id = :c and deleted_at is null order by `order`, id").param("c", centerId).query().listOfRows();
        Map<Long, Map<String, Object>> trainerById = trainers.byIds(rows.stream().map(r -> ((Number) r.get("trainer_id")).longValue()).distinct().toList());
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : rows) {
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
            m.put("is_visible", asInt(r.get("is_visible")));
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
            items.add(m);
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
        for (Map<String, Object> r : jdbc.sql("select e.*, exists (select 1 from center_exercises ce where ce.exercise_id = e.id and ce.center_id = :c) as is_owned" + where + " order by e.`order`, e.id limit :limit offset :offset")
                .params(bind).param("limit", perPage).param("offset", (long) (page - 1) * perPage).query().listOfRows()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", ((Number) r.get("id")).longValue());
            m.put("name", r.get("name"));
            m.put("equipment", r.get("equipment"));
            m.put("part", r.get("part"));
            m.put("order", ((Number) r.get("order")).longValue());
            m.put("is_owned", asInt(r.get("is_owned")));
            items.add(m);
        }
        Map<String, Object> body = Paginator.of(items, total, page, perPage, request.getRequestURL().toString());
        Map<String, Object> counts = new LinkedHashMap<>();
        counts.put("total", jdbc.sql("select count(*)" + search).params(bind).query(Long.class).single());
        counts.put("owned", jdbc.sql("select count(*)" + search + owned).params(bind).query(Long.class).single());
        body.put("counts", counts);
        return body;
    }

    private static int asInt(Object v) {
        return v instanceof Boolean b ? (b ? 1 : 0) : ((Number) v).intValue();
    }
}
