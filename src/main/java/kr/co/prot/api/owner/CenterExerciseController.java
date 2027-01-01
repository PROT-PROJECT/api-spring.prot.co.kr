package kr.co.prot.api.owner;

import jakarta.servlet.http.HttpServletRequest;
import java.sql.Types;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import kr.co.prot.api.auth.Account;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.Rules;
import kr.co.prot.api.trainerapp.TrainerCenter;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** PHP Owner\CenterExerciseController, Trainer\CenterExerciseController — 센터 보유 운동 담기와 빼기 */
@RestController
public class CenterExerciseController {

    private final JdbcClient jdbc;
    private final OwnerCenter ownerCenter;
    private final TrainerCenter trainerCenter;

    public CenterExerciseController(JdbcClient jdbc, OwnerCenter ownerCenter, TrainerCenter trainerCenter) {
        this.jdbc = jdbc;
        this.ownerCenter = ownerCenter;
        this.trainerCenter = trainerCenter;
    }

    /** exercise_ids: required array, 각 항목 required integer */
    private List<Long> ids(Map<String, Object> body) {
        Rules r = Rules.ofBody(Map.of(), Map.of());
        Object raw = body == null ? null : body.get("exercise_ids");
        List<Long> ids = new ArrayList<>();
        if (raw == null || (raw instanceof List<?> l && l.isEmpty())) {
            r.addError("exercise_ids", "exercise ids", ":attribute(을)를 입력해주세요.");
        } else if (!(raw instanceof List<?>)) {
            r.addError("exercise_ids", "exercise ids", ":attribute(은)는 배열이어야 합니다.");
        } else {
            List<?> list = (List<?>) raw;
            for (int i = 0; i < list.size(); i++) {
                String key = "exercise_ids." + i;
                Object v = list.get(i);
                if (v == null || (v instanceof String s && s.isBlank())) {
                    r.addErrorAlso(key, key, ":attribute(을)를 입력해주세요.");
                } else if (v instanceof Integer || v instanceof Long || (v instanceof String s2 && s2.trim().matches("[+-]?\\d{1,18}"))) {
                    ids.add(Long.valueOf(String.valueOf(v).trim().replaceFirst("^\\+", "")));
                } else {
                    r.addErrorAlso(key, key, ":attribute(은)는 정수여야 합니다.");
                }
            }
        }
        r.validate();
        return ids;
    }

    private Map<String, Object> ok() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", true);
        out.put("data", null);
        out.put("message", "성공적으로 처리되었습니다.");
        return out;
    }

    /** quantity: 선택, 정수 1~999 (안 보내면 1대) */
    private int quantity(Map<String, Object> body, boolean required) {
        Rules r = Rules.ofBody(body == null ? Map.of() : body, Map.of("quantity", "수량"));
        if (required) {
            r.required("quantity");
        }
        r.integerBetween("quantity", 1, 999);
        r.validate();
        return r.filled("quantity") ? Integer.parseInt(r.get("quantity").replaceFirst("^\\+", "")) : 1;
    }

    private void add(long centerId, List<Long> ids, int quantity) {
        Set<Long> unique = new LinkedHashSet<>(ids);
        long found = unique.isEmpty() ? 0 : jdbc.sql("select count(*) from exercises where deleted_at is null and id in (:ids)").param("ids", unique).query(Long.class).single();
        if (found != unique.size()) {
            throw new FailedException("없는 운동입니다.");
        }
        LocalDateTime now = LocalDateTime.now(Dates.SEOUL);
        StringBuilder values = new StringBuilder();
        for (Long id : unique) {
            values.append(values.length() == 0 ? "" : ", ").append("(").append(centerId).append(", ").append(id).append(", :q, :now, :now)");
        }
        jdbc.sql("insert ignore into center_exercises (center_id, exercise_id, quantity, created_at, updated_at) values " + values).param("q", quantity).param("now", now).update();
    }

    @PostMapping("/api/owner/center-exercises")
    Map<String, Object> ownerStore(@RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        List<Long> ids = ids(body);
        int quantity = quantity(body, false);
        long centerId = ownerCenter.currentOrFail(CurrentAccount.get().orElseThrow(), request.getHeader("X-Center-Id"));
        add(centerId, ids, quantity);
        return ok();
    }

    /** 보유 기구의 수량, 이 센터에서 보일 분류와 이름을 바꾼다 (part, name 을 안 보내면 그대로, 공용 값과 같으면 비운다. name 은 빈 값도 비운다). 공용 운동 목록은 바꾸지 않는다 */
    @PatchMapping("/api/owner/center-exercises/{exerciseId}")
    Map<String, Object> ownerQuantity(@PathVariable("exerciseId") String idText, @RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        int quantity = quantity(body, true);
        Rules own = Rules.ofBody(body, Map.of("part", "분류", "name", "기구 이름")).in("part", OwnerCatalogController.PARTS).string("name", 50).noControlChars("name");
        if (body != null && body.get("name") != null && !(body.get("name") instanceof String)) {
            own.addError("name", "기구 이름", ":attribute(은)는 문자열이어야 합니다.");
        }
        own.validate();
        long centerId = ownerCenter.currentOrFail(CurrentAccount.get().orElseThrow(), request.getHeader("X-Center-Id"));
        if (!idText.matches("\\d{1,18}")) {
            throw new FailedException("보유 중인 기구가 아닙니다.");
        }
        long exerciseId = Long.parseLong(idText);
        if (jdbc.sql("select count(*) from center_exercises where center_id = :c and exercise_id = :e").param("c", centerId).param("e", exerciseId).query(Long.class).single() == 0) {
            throw new FailedException("보유 중인 기구가 아닙니다.");
        }
        jdbc.sql("update center_exercises set updated_at = if(quantity <=> :q, updated_at, :now), quantity = :q where center_id = :c and exercise_id = :e")
                .param("q", quantity).param("now", LocalDateTime.now(Dates.SEOUL)).param("c", centerId).param("e", exerciseId).update();
        if (own.filled("part")) {
            jdbc.sql("update center_exercises set part = (select nullif(:p, e.part) from exercises e where e.id = :e), updated_at = :now where center_id = :c and exercise_id = :e")
                    .param("p", own.get("part")).param("now", LocalDateTime.now(Dates.SEOUL)).param("c", centerId).param("e", exerciseId).update();
        }
        // 빈 글은 null 로 들어오므로 키가 있는지로 본다
        if (body.containsKey("name")) {
            String common = jdbc.sql("select name from exercises where id = :e").param("e", exerciseId).query(String.class).single();
            String name = own.filled("name") && !own.get("name").equals(common) ? own.get("name") : null;
            jdbc.sql("update center_exercises set custom_name = :n, updated_at = :now where center_id = :c and exercise_id = :e")
                    .param("n", name, Types.VARCHAR).param("now", LocalDateTime.now(Dates.SEOUL)).param("c", centerId).param("e", exerciseId).update();
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("exercise_id", exerciseId);
        data.put("quantity", quantity);
        Map<String, Object> out = ok();
        out.put("data", data);
        return out;
    }

    @DeleteMapping("/api/owner/center-exercises")
    Map<String, Object> ownerDestroy(@RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        List<Long> ids = ids(body);
        long centerId = ownerCenter.currentOrFail(CurrentAccount.get().orElseThrow(), request.getHeader("X-Center-Id"));
        if (!ids.isEmpty()) {
            jdbc.sql("delete from center_exercises where center_id = :c and exercise_id in (:ids)").param("c", centerId).param("ids", ids).update();
        }
        return ok();
    }

    @PostMapping("/api/trainer/center-exercises")
    Map<String, Object> trainerStore(@RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        List<Long> ids = ids(body);
        Account trainer = CurrentAccount.get().orElseThrow();
        long centerId = trainerCenter.currentOrFail(trainer, request.getHeader("X-Center-Id"));
        add(centerId, ids, 1);
        return ok();
    }
}
