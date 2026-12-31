package kr.co.prot.api.auth;

import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.Rules;
import kr.co.prot.api.trainerapp.TrainerMeController;
import kr.co.prot.api.user.UserController;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * PHP Api\AuthController, Api\Trainer\AuthController 의 signIn, restore (휴대폰 인증 뒤 로그인, 탈퇴한 계정 복구).
 * 인증번호 발송, 확인(contact-verifications)은 PHP 가 하고, 여기서는 그 결과인 contact_verifications 행만 본다 (30분 안에 인증, 쓰면 지움).
 * 토큰 모양은 JwtIssuer, 요청 횟수 제한은 AuthThrottle
 */
@RestController
public class SignInController {

    private static final String REQUIRED_MESSAGE = "휴대폰 인증을 완료해 주세요.";
    private static final String SUSPENDED_MESSAGE = "이용이 정지된 계정입니다.";
    private static final int VERIFIED_TTL_MINUTES = 30;
    private static final int REJOIN_BLOCKED_DAYS = 7;

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final JwtIssuer jwt;
    private final UserController users;
    private final TrainerMeController trainers;

    public SignInController(JdbcClient jdbc, TransactionTemplate tx, JwtIssuer jwt, UserController users, TrainerMeController trainers) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.jwt = jwt;
        this.users = users;
        this.trainers = trainers;
    }

    @PostMapping("/api/sign-in")
    Map<String, Object> userSignIn(@RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        return signIn(AccountType.USER, body, request);
    }

    @PostMapping("/api/sign-in/restore")
    Map<String, Object> userRestore(@RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        return restore(AccountType.USER, body, request);
    }

    @PostMapping("/api/trainer/sign-in")
    Map<String, Object> trainerSignIn(@RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        return signIn(AccountType.TRAINER, body, request);
    }

    @PostMapping("/api/trainer/sign-in/restore")
    Map<String, Object> trainerRestore(@RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        return restore(AccountType.TRAINER, body, request);
    }

    /** AuthenticatesByContact::signInByContact */
    private Map<String, Object> signIn(AccountType type, Map<String, Object> body, HttpServletRequest request) {
        String contact = contact(body);
        if (!isVerified(type, contact)) {
            throw new FailedException(REQUIRED_MESSAGE);
        }
        if (isContactSuspended(type, contact)) {
            throw new FailedException(SUSPENDED_MESSAGE);
        }
        List<Map<String, Object>> found = jdbc.sql("select id from " + type.table() + " where contact = :c and deleted_at is null order by id limit 1")
                .param("c", contact).query().listOfRows();
        if (found.isEmpty()) {
            return notFound(type, contact);
        }
        long id = ((Number) found.get(0).get("id")).longValue();
        if (!Boolean.TRUE.equals(tx.execute(s -> consume(type, contact)))) {
            throw new FailedException(REQUIRED_MESSAGE);
        }
        return withToken(type, id, request, "result", "signed_in");
    }

    /** 가입 정보가 없거나 탈퇴하고 7일 안인 계정이면 토큰 없이 결과만 준다 */
    private Map<String, Object> notFound(AccountType type, String contact) {
        Map<String, Object> w = findRestorable(type, contact);
        if (w == null) {
            return success(map("result", "not_registered"));
        }
        String deletedAt = ts(w.get("deleted_at"));
        String restorableUntil = LocalDateTime.parse(deletedAt.replace(' ', 'T')).plusDays(REJOIN_BLOCKED_DAYS).format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        if (type == AccountType.USER) {
            List<Map<String, Object>> center = w.get("center_id") == null ? List.of()
                    : jdbc.sql("select name from centers where id = :id").param("id", w.get("center_id")).query().listOfRows();
            Map<String, Object> card = map("name", w.get("name"), "nickname", w.get("nickname"), "created_at", ts(w.get("created_at")),
                    "center_name", center.isEmpty() ? null : center.get(0).get("name"));
            return success(map("result", "withdrawn", "deleted_at", deletedAt, "restorable_until", restorableUntil, "withdrawn_user", card));
        }
        return success(map("result", "withdrawn", "restorable_until", restorableUntil,
                "withdrawn_trainer", map("name", w.get("name"), "created_at", ts(w.get("created_at")))));
    }

    /** restore — 탈퇴한 계정 복구와 로그인 */
    private Map<String, Object> restore(AccountType type, Map<String, Object> body, HttpServletRequest request) {
        String contact = contact(body);
        if (!isVerified(type, contact)) {
            throw new FailedException(REQUIRED_MESSAGE);
        }
        if (isContactSuspended(type, contact)) {
            throw new FailedException(SUSPENDED_MESSAGE);
        }
        Map<String, Object> w = findRestorable(type, contact);
        if (w == null) {
            throw new FailedException("복구할 수 있는 계정이 없습니다.");
        }
        long id = ((Number) w.get("id")).longValue();
        Boolean restored = tx.execute(s -> {
            if (!consume(type, contact)) {
                return false;
            }
            // 초 아래는 버린다. datetime 열이 반올림하면 바로 발급하는 토큰이 복구 시각보다 앞서게 된다
            LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
            // Eloquent restore(): deleted_at 을 비우고 updated_at 을 갱신한다. 복구 시각(restored_at)도 남긴다
            jdbc.sql("update " + type.table() + " set withdraw_reason = null, deleted_at = null, restored_at = :now, updated_at = :now where id = :id")
                    .param("now", now).param("id", id).update();
            return true;
        });
        if (!Boolean.TRUE.equals(restored)) {
            throw new FailedException(REQUIRED_MESSAGE);
        }
        return withToken(type, id, request);
    }

    Map<String, Object> withToken(AccountType type, long id, HttpServletRequest request, Object... head) {
        Map<String, Object> data = new LinkedHashMap<>();
        for (int i = 0; i < head.length; i += 2) {
            data.put((String) head[i], head[i + 1]);
        }
        data.put("token", jwt.issue(type, id, request.getRequestURL().toString()));
        // 새로 들어오는 것이라 화면이 보낸 예전 센터 대신 저장된 지금 센터를 돌려준다 (X-Center-Id 를 넘기지 않는다)
        Account account = new Account(type, id);
        data.put(type == AccountType.USER ? "user" : "trainer", type == AccountType.USER ? users.resource(account, null) : trainers.resource(account, null));
        return success(data);
    }

    // AuthRequest: contact required, string, max:20, 휴대폰 정규식. 검증만 하고 값은 숫자만 남겨 돌려준다
    String contact(Map<String, Object> body) {
        Rules rules = newRules(body, "contact");
        addContactRules(rules, body);
        rules.validate();
        return rules.get("contact").replaceAll("[^0-9]", "");
    }

    static Rules newRules(Map<String, Object> body, String... fields) {
        return newRules(body, Map.of(), fields);
    }

    /** extra: 항목 이름을 덮어쓴다 (같은 code 라도 인증번호, 헬스장 코드로 다르다) */
    static Rules newRules(Map<String, Object> body, Map<String, String> extra, String... fields) {
        Map<String, String> params = new java.util.HashMap<>();
        for (String f : fields) {
            Object raw = body == null ? null : body.get(f);
            if (raw != null) {
                params.put(f, raw instanceof Boolean b ? (b ? "1" : "0") : raw.toString());
            }
        }
        Map<String, String> names = new java.util.HashMap<>(Map.of("contact", "연락처", "name", "이름", "gender", "성별", "email", "이메일", "password", "비밀번호", "keep_login", "로그인 상태 유지", "code", "인증번호"));
        names.putAll(extra);
        return new Rules(params, names);
    }

    /** 휴대폰 규칙을 rules 에 더한다 (validate 는 부르는 쪽이) */
    static void addContactRules(Rules rules, Map<String, Object> body) {
        Object raw = body == null ? null : body.get("contact");
        if (raw != null && !(raw instanceof String)) {
            rules.addError("contact", "연락처", ":attribute(은)는 문자열이어야 합니다.");
            return;
        }
        rules.required("contact").string("contact", 20);
        // Laravel 은 규칙마다 따로 검사해 max 와 regex 가 함께 실패하면 둘 다 낸다
        if (rules.filled("contact") && !rules.get("contact").matches("(\\d-?){9,10}\\d")) {
            rules.addErrorAlso("contact", "연락처", ":attribute 형식이 올바르지 않습니다.");
        }
    }

    // ContactVerification::TOKEN_HEADER — 인증번호를 확인한 요청에만 준 값. 값이 있는 행은 그 값을 보낸 요청만 쓴다
    private static final String TOKEN_HEADER = "X-Verification-Token";

    static String tokenHash(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String requestTokenHash() {
        String token = RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes a ? a.getRequest().getHeader(TOKEN_HEADER) : null;
        return tokenHash(token == null ? "" : token);
    }

    // ContactVerification::isVerified — 인증을 마친 지 30분 안
    boolean isVerified(AccountType type, String contact) {
        return jdbc.sql("select count(*) from contact_verifications where contact = :c and account_type = :t and verified_at >= :since and (token_hash is null or token_hash = :h)")
                .param("c", contact).param("t", type.morph()).param("h", requestTokenHash())
                .param("since", LocalDateTime.now(Dates.SEOUL).minusMinutes(VERIFIED_TTL_MINUTES)).query(Long.class).single() > 0;
    }

    // 확인할 때 받은 값이 저장된 기록이고 요청의 값이 같은 때
    boolean hasVerificationToken(AccountType type, String contact) {
        return jdbc.sql("select count(*) from contact_verifications where contact = :c and account_type = :t and token_hash = :h")
                .param("c", contact).param("t", type.morph()).param("h", requestTokenHash()).query(Long.class).single() > 0;
    }

    // ContactVerification::consume — 행을 잠그고 지운다 (이미 썼으면 false). 트랜잭션 안에서 부른다
    boolean consume(AccountType type, String contact) {
        List<Map<String, Object>> rows = jdbc.sql("select id from contact_verifications where contact = :c and account_type = :t and verified_at >= :since and (token_hash is null or token_hash = :h) for update")
                .param("c", contact).param("t", type.morph()).param("h", requestTokenHash())
                .param("since", LocalDateTime.now(Dates.SEOUL).minusMinutes(VERIFIED_TTL_MINUTES)).query().listOfRows();
        if (rows.isEmpty()) {
            return false;
        }
        for (Map<String, Object> r : rows) {
            jdbc.sql("delete from contact_verifications where id = :id").param("id", r.get("id")).update();
        }
        return true;
    }

    // SuspendsAccount::isContactSuspended — 탈퇴한 계정도 본다
    boolean isContactSuspended(AccountType type, String contact) {
        return jdbc.sql("select count(*) from " + type.table() + " where contact = :c and suspended_at is not null").param("c", contact).query(Long.class).single() > 0;
    }

    // 7일 안에 탈퇴한 계정 중 가장 최근 것
    private Map<String, Object> findRestorable(AccountType type, String contact) {
        List<Map<String, Object>> rows = jdbc.sql("select * from " + type.table() + " where contact = :c and deleted_at is not null and deleted_at > :since order by deleted_at desc, id desc limit 1")
                .param("c", contact).param("since", LocalDateTime.now(Dates.SEOUL).minusDays(REJOIN_BLOCKED_DAYS)).query().listOfRows();
        return rows.isEmpty() ? null : rows.get(0);
    }

    // JDBC 가 돌려주는 시각(Timestamp)을 'Y-m-d H:i:s' 로 (Dates.plain 은 LocalDateTime 만 안다)
    static String ts(Object v) {
        return Dates.plain(v instanceof java.sql.Timestamp t ? t.toLocalDateTime() : v);
    }

    static Map<String, Object> success(Object data) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", data);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }

    static Map<String, Object> map(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return m;
    }
}
