package kr.co.prot.api.owner;

import jakarta.servlet.http.HttpServletRequest;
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

    private void add(long centerId, List<Long> ids) {
        Set<Long> unique = new LinkedHashSet<>(ids);
        long found = unique.isEmpty() ? 0 : jdbc.sql("select count(*) from exercises where deleted_at is null and id in (:ids)").param("ids", unique).query(Long.class).single();
        if (found != unique.size()) {
            throw new FailedException("없는 운동입니다.");
        }
        LocalDateTime now = LocalDateTime.now(Dates.SEOUL);
        StringBuilder values = new StringBuilder();
        for (Long id : unique) {
            values.append(values.length() == 0 ? "" : ", ").append("(").append(centerId).append(", ").append(id).append(", :now, :now)");
        }
        jdbc.sql("insert ignore into center_exercises (center_id, exercise_id, created_at, updated_at) values " + values).param("now", now).update();
    }

    @PostMapping("/api/owner/center-exercises")
    Map<String, Object> ownerStore(@RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        List<Long> ids = ids(body);
        long centerId = ownerCenter.currentOrFail(CurrentAccount.get().orElseThrow(), request.getHeader("X-Center-Id"));
        add(centerId, ids);
        return ok();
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
        add(centerId, ids);
        return ok();
    }
}
