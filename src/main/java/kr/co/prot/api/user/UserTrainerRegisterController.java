package kr.co.prot.api.user;

import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.auth.Account;
import kr.co.prot.api.auth.AuthThrottle;
import kr.co.prot.api.auth.RateCounter;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.center.CurrentCenter;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.Rules;
import kr.co.prot.api.trainer.TrainerSummaries;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** PHP Api\TrainerUserController::store — 트레이너 코드로 지금 센터 트레이너를 등록한다 (TrainerUser source CODE) */
@RestController
public class UserTrainerRegisterController {

    private static final String UNKNOWN_CODE = "트레이너 코드를 다시 확인해주세요.";

    private final RateCounter counter;
    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final CurrentCenter currentCenter;
    private final TrainerSummaries trainers;

    public UserTrainerRegisterController(JdbcClient jdbc, TransactionTemplate tx, CurrentCenter currentCenter, TrainerSummaries trainers, RateCounter counter) {
        this.counter = counter;
        this.jdbc = jdbc;
        this.tx = tx;
        this.currentCenter = currentCenter;
        this.trainers = trainers;
    }

    /**
     * 등록하기 전에 코드 주인을 알려 준다. 트레이너 개인 코드면 이 헬스장에서 활동 중인 트레이너를 보여 주고(등록 여부 포함),
     * 지금 헬스장의 코드면 그 이름만 알려 개인 코드와 구분한다. 아무것도 등록하지 않는다
     */
    @GetMapping("/api/trainer-users/lookup")
    Map<String, Object> lookup(@RequestParam Map<String, String> params, HttpServletRequest request) {
        String raw = params.get("trainer_code");
        Rules r = Rules.ofBody(raw == null ? Map.of() : Map.of("trainer_code", raw), Map.of("trainer_code", "트레이너 코드"));
        r.required("trainer_code");
        if (raw != null && !raw.isEmpty() && raw.codePointCount(0, raw.length()) != 5) {
            r.addError("trainer_code", "트레이너 코드", ":attribute(은)는 5자여야 합니다.");
        }
        r.validate();
        Account user = CurrentAccount.get().orElseThrow();
        long centerId = currentCenter.idOrFail(user, request.getHeader("X-Center-Id"));
        // 코드를 하나씩 넣어 보는 것을 막는다 (계정마다, 접속 주소마다 1분 한도)
        synchronized (counter) {
            String accountKey = "trainer-code-lookup:user:" + user.id();
            String ipKey = "trainer-code-lookup:ip:" + AuthThrottle.clientIp(request);
            if (counter.tooMany(accountKey, 20) || counter.tooMany(ipKey, 60)) {
                throw new FailedException("잠시 후 다시 시도해주세요.");
            }
            counter.hit(accountKey, 60);
            counter.hit(ipKey, 60);
        }
        String code = raw.toUpperCase().replaceAll("[^A-Z0-9]", "");
        Map<String, Object> data = new LinkedHashMap<>();
        List<Long> found = jdbc.sql("select id from trainers where trainer_code = :c and deleted_at is null").param("c", code).query(Long.class).list();
        if (!found.isEmpty()) {
            long trainerId = found.get(0);
            boolean bookable = jdbc.sql("select count(*) from center_trainers ct join trainers t on t.id = ct.trainer_id and t.deleted_at is null and t.suspended_at is null where ct.center_id = :c and ct.trainer_id = :t and ct.status = 'ACTIVE'")
                    .param("c", centerId).param("t", trainerId).query(Long.class).single() > 0;
            if (!bookable) {
                // 조회만 하는 경로라 다른 헬스장 트레이너 코드도 없는 코드와 같게 거절한다 (등록할 때의 문구는 그대로)
                throw new FailedException(UNKNOWN_CODE);
            }
            boolean registered = jdbc.sql("select count(*) from trainer_users tu join center_users cu on cu.id = tu.center_user_id and cu.deleted_at is null where tu.trainer_id = :t and cu.center_id = :c and cu.user_id = :u")
                    .param("t", trainerId).param("c", centerId).param("u", user.id()).query(Long.class).single() > 0;
            data.put("kind", "TRAINER");
            data.put("trainer", trainers.byIds(List.of(trainerId)).get(trainerId));
            data.put("registered", registered);
        } else {
            // 헬스장 코드는 대표 로그인 ID 이기도 해서, 내가 지금 있는 헬스장의 코드만 알려 준다 (다른 헬스장 코드는 없는 코드와 같게 거절)
            List<String> centerName = jdbc.sql("select name from centers where code = :c and id = :id and deleted_at is null").param("c", code).param("id", centerId).query(String.class).list();
            if (centerName.isEmpty()) {
                throw new FailedException(UNKNOWN_CODE);
            }
            data.put("kind", "CENTER");
            data.put("center", Map.of("name", centerName.get(0)));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", true);
        out.put("data", data);
        out.put("message", "성공적으로 처리되었습니다.");
        return out;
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
