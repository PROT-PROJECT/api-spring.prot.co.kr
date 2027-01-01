package kr.co.prot.api.auth;

import kr.co.prot.api.common.ConsentVersions;
import jakarta.servlet.http.HttpServletRequest;
import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.Rules;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * PHP Api\AuthController::signUp, Api\Trainer\AuthController::signUp — 휴대폰 인증 뒤 가입 (AuthenticatesByContact::signUpByContact).
 * 인증 확인과 소비, 토큰은 SignInController 와 같다. 트레이너 코드는 매번 무작위라 값이 아니라 모양(5자)만 PHP 와 맞는다
 */
@RestController
public class SignUpController {

    private static final String CODE_CHARACTERS = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
    private static final List<String> PLATFORMS = List.of("IOS", "ANDROID", "WEB");
    private static final java.util.Set<String> ACCEPTED = java.util.Set.of("yes", "on", "1", "true");

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final SignInController auth;
    private final SecureRandom random = new SecureRandom();

    public SignUpController(JdbcClient jdbc, TransactionTemplate tx, SignInController auth) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.auth = auth;
    }

    @PostMapping("/api/sign-up")
    Map<String, Object> userSignUp(@RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        Rules rules = SignInController.newRules(body, "name", "contact");
        addName(rules, body);
        SignInController.addContactRules(rules, body);
        accepted(rules, body, "age", "만 14세 이상");
        accepted(rules, body, "terms", "서비스 이용약관");
        accepted(rules, body, "privacy", "개인정보 처리방침");
        boolean marketingAgreed = optional(rules, body, "marketing", "마케팅 정보 수신");
        boolean locationAgreed = optional(rules, body, "location", "위치기반서비스 이용약관");
        rules.validate();
        String contact = rules.get("contact").replaceAll("[^0-9]", "");
        String platform = platform(request);
        return signUp(AccountType.USER, contact, request, now -> {
            long id = insert("insert into users (name, contact, terms_agreed_at, marketing_agreed_at, created_at, updated_at) values (:n, :c, :now, :m, :now, :now)",
                    Map.of("n", rules.get("name"), "c", contact, "now", now), marketingAgreed ? now : null);
            consent("user", id, "USER_TERMS", platform, now);
            if (marketingAgreed) {
                consent("user", id, "MARKETING", platform, now);
            }
            if (locationAgreed) {
                jdbc.sql("update users set location_agreed_at = :now where id = :id").param("now", now).param("id", id).update();
                consent("user", id, "LOCATION_TERMS", platform, now);
            }
            return id;
        });
    }

    @PostMapping("/api/trainer/sign-up")
    Map<String, Object> trainerSignUp(@RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        Rules rules = SignInController.newRules(body, "name", "gender", "contact");
        addName(rules, body);
        rules.in("gender", List.of("MALE", "FEMALE"));
        SignInController.addContactRules(rules, body);
        accepted(rules, body, "terms", "서비스 이용약관");
        accepted(rules, body, "privacy", "개인정보 처리방침");
        accepted(rules, body, "profile", "프로필 공개 및 개인정보 제공");
        rules.validate();
        String contact = rules.get("contact").replaceAll("[^0-9]", "");
        // 성별은 수집·이용과 공개에 모두 동의해야 저장한다
        String gender = laravelBoolean(agree(body, "gender_collect")) && laravelBoolean(agree(body, "gender_public")) ? rules.get("gender") : null;
        String platform = platform(request);
        return signUp(AccountType.TRAINER, contact, request, now -> {
            long id = insert("insert into trainers (name, gender, contact, terms_agreed_at, trainer_code, created_at, updated_at) values (:n, :g, :c, :now, :code, :now, :now)",
                    new java.util.HashMap<String, Object>() {{
                        put("n", rules.get("name")); put("g", gender); put("c", contact); put("now", now); put("code", newTrainerCode());
                    }}, null);
            jdbc.sql("insert into trainer_profiles (trainer_id, created_at, updated_at) values (:id, :now, :now)").param("id", id).param("now", now).update();
            consent("trainer", id, "TRAINER_TERMS", platform, now);
            consent("trainer", id, "TRAINER_PROFILE", platform, now);
            if (gender != null) {
                consent("trainer", id, "TRAINER_GENDER", platform, now);
            }
            return id;
        });
    }

    private Map<String, Object> signUp(AccountType type, String contact, HttpServletRequest request, java.util.function.Function<LocalDateTime, Long> create) {
        if (!auth.isVerified(type, contact)) {
            throw new FailedException("휴대폰 인증을 완료해 주세요.");
        }
        String rejected = joinBlockedMessage(type, contact);
        if (rejected == null && auth.isContactSuspended(type, contact)) {
            rejected = "이용이 정지된 계정입니다.";
        }
        if (rejected != null) {
            throw new FailedException(rejected);
        }
        Long id = tx.execute(s -> auth.consume(type, contact) ? create.apply(LocalDateTime.now(Dates.SEOUL)) : null);
        if (id == null) {
            throw new FailedException("휴대폰 인증을 완료해 주세요.");
        }
        return auth.withToken(type, id, request);
    }

    // JoinsByContact::getJoinBlockedMessage
    private String joinBlockedMessage(AccountType type, String contact) {
        if (jdbc.sql("select count(*) from " + type.table() + " where contact = :c and deleted_at is null").param("c", contact).query(Long.class).single() > 0) {
            return "이미 가입된 휴대폰 번호입니다.";
        }
        if (jdbc.sql("select count(*) from " + type.table() + " where contact = :c and deleted_at > :since").param("c", contact)
                .param("since", LocalDateTime.now(Dates.SEOUL).minusDays(7)).query(Long.class).single() > 0) {
            return "탈퇴 후 7일 이내에는 재가입이 불가합니다.";
        }
        return null;
    }

    private long insert(String sql, Map<String, Object> params, LocalDateTime marketingAgreedAt) {
        GeneratedKeyHolder keys = new GeneratedKeyHolder();
        var stmt = jdbc.sql(sql);
        for (var e : params.entrySet()) {
            stmt = stmt.param(e.getKey(), e.getValue());
        }
        if (sql.contains(":m")) {
            stmt = stmt.param("m", marketingAgreedAt);
        }
        stmt.update(keys);
        return keys.getKey().longValue();
    }

    private void consent(String morph, long id, String document, String platform, LocalDateTime now) {
        jdbc.sql("insert into consent_records (account_type, account_id, document, version, center_id, platform, agreed_at, created_at, updated_at) values (:t, :id, :d, :v, null, :p, :now, :now, :now)")
                .param("t", morph).param("id", id).param("d", document).param("v", ConsentVersions.of(document))
                .param("p", platform, java.sql.Types.VARCHAR).param("now", now).update();
    }

    // ClientPlatform::fromRequest
    private static String platform(HttpServletRequest request) {
        String p = request.getHeader("X-Client-Platform");
        return p != null && PLATFORMS.contains(p) ? p : null;
    }

    private String newTrainerCode() {
        while (true) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 5; i++) {
                sb.append(CODE_CHARACTERS.charAt(random.nextInt(CODE_CHARACTERS.length())));
            }
            if (jdbc.sql("select count(*) from trainers where trainer_code = :c").param("c", sb.toString()).query(Long.class).single() == 0) {
                return sb.toString();
            }
        }
    }

    private static void addName(Rules rules, Map<String, Object> body) {
        Object raw = body == null ? null : body.get("name");
        if (raw != null && !(raw instanceof String)) {
            rules.addError("name", "이름", ":attribute(은)는 문자열이어야 합니다.");
        } else {
            rules.required("name").string("name", 50);
        }
    }

    private static Object agree(Map<String, Object> body, String key) {
        return body != null && body.get("agrees") instanceof Map<?, ?> m ? m.get(key) : null;
    }

    // 선택 동의 (nullable|boolean): 1, 0, true, false 만 받고 빠졌으면 동의하지 않은 것
    private static boolean optional(Rules rules, Map<String, Object> body, String key, String label) {
        Object v = agree(body, key);
        if (v != null && !List.of("1", "0", "true", "false").contains(v.toString()) || v instanceof String s && !List.of("1", "0").contains(s)) {
            rules.addError("agrees." + key, label, ":attribute(은)는 참 또는 거짓이어야 합니다.");
        }
        return v != null && List.of("1", "true").contains(v.toString());
    }

    // accepted — "yes", "on", 1, "1", true, "true" 만 동의로 본다. 빠졌어도 실패한다
    private static void accepted(Rules rules, Map<String, Object> body, String key, String label) {
        if (!isAccepted(body, key)) {
            rules.addError("agrees." + key, label, ":attribute에 동의해야 합니다.");
        }
    }

    /** Laravel $request->boolean (PHP FILTER_VALIDATE_BOOLEAN): 1, true, on, yes 를 대소문자 구분 없이 참으로 본다. 숫자 1.0 도 "1" 이 되어 참, 배열 등은 거짓 */
    private static boolean laravelBoolean(Object v) {
        if (v instanceof Boolean b) {
            return b;
        }
        if (v instanceof Number n) {
            return n.doubleValue() == 1.0;
        }
        return v instanceof String s && List.of("1", "true", "on", "yes").contains(s.trim().toLowerCase());
    }

    private static boolean isAccepted(Map<String, Object> body, String key) {
        Object v = agree(body, key);
        String text = v == null ? null : v instanceof Boolean b ? (b ? "1" : "0") : v.toString();
        return text != null && ACCEPTED.contains(text);
    }
}
