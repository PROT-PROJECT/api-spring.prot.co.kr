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
import org.springframework.web.bind.annotation.GetMapping;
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
            long price = ((Number) r.get("price")).longValue();
            long count = ((Number) r.get("lesson_count")).longValue();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", ((Number) r.get("id")).longValue());
            m.put("trainer_id", trainer.id());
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
            items.add(m);
        }
        return ok(items);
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
