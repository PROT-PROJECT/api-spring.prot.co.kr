package kr.co.prot.api.user;

import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.auth.Account;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.center.CurrentCenter;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.Rules;
import kr.co.prot.api.trainer.TrainerSummaries;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\TrainerUserController::store — 트레이너 코드로 지금 센터 트레이너를 등록한다 (TrainerUser source CODE) */
@RestController
public class UserTrainerRegisterController {

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final CurrentCenter currentCenter;
    private final TrainerSummaries trainers;

    public UserTrainerRegisterController(JdbcClient jdbc, TransactionTemplate tx, CurrentCenter currentCenter, TrainerSummaries trainers) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.currentCenter = currentCenter;
        this.trainers = trainers;
    }

    @PostMapping("/api/trainer-users")
    Map<String, Object> store(@RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        Map<String, Object> in = body == null ? Map.of() : body;
        Object raw = in.get("trainer_code");
        boolean emptyContainer = (raw instanceof List<?> l0 && l0.isEmpty()) || (raw instanceof Map<?, ?> m0 && m0.isEmpty());
        Rules r = Rules.ofBody(raw instanceof String || raw instanceof Number ? Map.of("trainer_code", raw) : Map.of(), Map.of());
        if (!(raw instanceof List || raw instanceof Map) || emptyContainer) {
            r.required("trainer_code");
        }
        if (emptyContainer) {
            // required 가 이미 낸 오류
        } else if (raw instanceof List || raw instanceof Map) {
            r.addError("trainer_code", "trainer code", ":attribute(은)는 문자열이어야 합니다.");
            r.addErrorAlso("trainer_code", "trainer code", ":attribute(은)는 5자여야 합니다.");
        } else if (raw instanceof Number n) {
            r.addError("trainer_code", "trainer code", ":attribute(은)는 문자열이어야 합니다.");
            if (String.valueOf(n).length() != 5) {
                r.addErrorAlso("trainer_code", "trainer code", ":attribute(은)는 5자여야 합니다.");
            }
        } else if (raw instanceof String s && !s.isEmpty() && s.codePointCount(0, s.length()) != 5) {
            r.addError("trainer_code", "trainer code", ":attribute(은)는 5자여야 합니다.");
        }
        r.validate();
        Account user = CurrentAccount.get().orElseThrow();
        long centerId = currentCenter.idOrFail(user, request.getHeader("X-Center-Id"));
        long centerUserId = jdbc.sql("select id from center_users where center_id = :c and user_id = :u and deleted_at is null").param("c", centerId).param("u", user.id()).query(Long.class).single();
        String code = ((String) raw).toUpperCase().replaceAll("[^A-Z0-9]", "");
        List<Long> found = jdbc.sql("select id from trainers where trainer_code = :c and deleted_at is null").param("c", code).query(Long.class).list();
        if (found.isEmpty()) {
            throw new FailedException("트레이너 코드를 다시 확인해주세요.");
        }
        long trainerId = found.get(0);
        boolean bookable = jdbc.sql("select count(*) from center_trainers ct join trainers t on t.id = ct.trainer_id and t.deleted_at is null and t.suspended_at is null where ct.center_id = :c and ct.trainer_id = :t and ct.status = 'ACTIVE'")
                .param("c", centerId).param("t", trainerId).query(Long.class).single() > 0;
        if (!bookable) {
            throw new FailedException("이 헬스장에서 활동 중인 트레이너가 아닙니다.");
        }
        Map<String, Object> data = tx.execute(st -> {
            jdbc.sql("select id from trainers where id = :id lock in share mode").param("id", trainerId).query().listOfRows();
            jdbc.sql("select id from center_users where id = :id for update").param("id", centerUserId).query().listOfRows();
            if (jdbc.sql("select count(*) from trainer_users where trainer_id = :t and center_user_id = :cu").param("t", trainerId).param("cu", centerUserId).query(Long.class).single() > 0) {
                return null;
            }
            LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
            GeneratedKeyHolder keys = new GeneratedKeyHolder();
            jdbc.sql("insert into trainer_users (trainer_id, center_user_id, source, created_at, updated_at) values (:t, :cu, 'CODE', :now, :now)")
                    .param("t", trainerId).param("cu", centerUserId).param("now", now).update(keys);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", keys.getKey().longValue());
            m.put("trainer_id", trainerId);
            m.put("center_user_id", centerUserId);
            m.put("source", "CODE");
            m.put("coaching_memo", null);
            m.put("memo_updated_at", null);
            m.put("created_at", Dates.isoUtc(Dates.plain(now)));
            m.put("trainer", trainers.byIds(List.of(trainerId)).get(trainerId));
            return m;
        });
        if (data == null) {
            throw new FailedException("이미 등록한 트레이너입니다.");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", true);
        out.put("data", data);
        out.put("message", "성공적으로 처리되었습니다.");
        return out;
    }
}
