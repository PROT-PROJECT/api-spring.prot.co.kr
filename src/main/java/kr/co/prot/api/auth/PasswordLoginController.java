package kr.co.prot.api.auth;

import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.admin.AdminCenterController;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.LaravelCrypt;
import kr.co.prot.api.common.PasswordRule;
import kr.co.prot.api.common.Rules;
import kr.co.prot.api.common.ValidationFailedException;
import kr.co.prot.api.owner.OwnerAccountController;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * PHP Api\AdminController::login (관리자 이메일 로그인), Owner\AuthController::signIn (대표 헬스장 코드 로그인).
 * 비밀번호는 bcrypt (PHP Hash::check 와 같은 $2y$ 해시). 틀리면 LoginThrottle 로 센다
 */
@RestController
public class PasswordLoginController {

    private static final String OWNER_FAILED = "헬스장 코드 또는 비밀번호가 맞지 않습니다.";
    private static final String ADMIN_FAILED = "이메일 또는 비밀번호를 잘못 입력했습니다.";
    private static final String TOTP_WRONG = "인증 코드가 맞지 않습니다.";
    private static final String TOTP_LOCKED = "인증 코드를 여러 번 잘못 입력했습니다. 15분 후 다시 시도해주세요.";
    private static final long SHORT_LOGIN_TTL_MINUTES = 1440;
    static final java.util.regex.Pattern EMAIL = java.util.regex.Pattern.compile("^[A-Za-z0-9.!#$%&'*+/=?^_`{|}~-]+@[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?(?:\\.[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?)+$");

    private final JdbcClient jdbc;
    private final JwtIssuer jwt;
    private final LoginThrottle throttle;
    private final BCryptPasswordEncoder bcrypt = new BCryptPasswordEncoder();
    private final OwnerAccountController owners;
    private final AdminCenterController admins;
    private final long defaultTtl;
    private final SignInController auth;
    private final org.springframework.transaction.support.TransactionTemplate tx;
    private final kr.co.prot.api.admin.AdminActivityLog activityLog;
    private final LaravelCrypt crypt;
    private final RateCounter counter;

    public PasswordLoginController(JdbcClient jdbc, JwtIssuer jwt, LoginThrottle throttle, OwnerAccountController owners, AdminCenterController admins, SignInController auth, org.springframework.transaction.support.TransactionTemplate tx,
                                   kr.co.prot.api.admin.AdminActivityLog activityLog, LaravelCrypt crypt, RateCounter counter,
                                   @org.springframework.beans.factory.annotation.Value("${prot.jwt.ttl:43200}") long defaultTtl) {
        this.jdbc = jdbc;
        this.jwt = jwt;
        this.throttle = throttle;
        this.owners = owners;
        this.admins = admins;
        this.defaultTtl = defaultTtl;
        this.auth = auth;
        this.tx = tx;
        this.activityLog = activityLog;
        this.crypt = crypt;
        this.counter = counter;
    }

    @PostMapping("/api/admin/login")
    Map<String, Object> adminLogin(@RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        Rules rules = SignInController.newRules(body, Map.of("code", "인증 코드"), "email", "password", "code");
        // email 규칙에는 string 규칙이 없다. 글자가 아닌 값은 형식 오류다
        rules.required("email").string("email", 254);
        if (rules.filled("email") && !rules.hasError("email") && (!(body.get("email") instanceof String) || !EMAIL.matcher(rules.get("email")).matches())) {
            rules.addError("email", "이메일", ":attribute(은)는 이메일 형태여야 합니다.");
        }
        string(rules, body, "password", "비밀번호", 500);
        Object rawCode = body == null ? null : body.get("code");
        if (rawCode != null && !(rawCode instanceof String)) {
            rules.addError("code", "인증 코드", ":attribute(은)는 문자열이어야 합니다.");
        } else {
            rules.string("code", 10);
        }
        rules.validate();
        String email = rules.get("email");
        List<Map<String, Object>> found = jdbc.sql("select id, password, totp_secret, totp_confirmed_at from admins where email = :e and deleted_at is null limit 1").param("e", email).query().listOfRows();
        Long id = found.isEmpty() ? null : ((Number) found.get(0).get("id")).longValue();
        String key = LoginThrottle.key("admin", id, email, AuthThrottle.clientIp(request));
        String locked = throttle.lockedMessage(key);
        if (locked != null) {
            throw new FailedException(locked);
        }
        if (id == null || !matches(rawPassword(body), (String) found.get(0).get("password"))) {
            throttle.hit(key);
            Map<String, List<String>> errors = new LinkedHashMap<>();
            errors.put("email", List.of(ADMIN_FAILED));
            throw new ValidationFailedException(errors);
        }
        throttle.clear(key);
        // 2단계 인증을 등록한 관리자는 코드까지 맞아야 토큰을 준다
        if (found.get(0).get("totp_confirmed_at") != null) {
            if (!rules.filled("code") || rules.get("code").isEmpty()) {
                return success(Map.of("two_factor_required", true));
            }
            consumeTotpCode(id, (String) found.get(0).get("totp_secret"), rules.get("code"));
        }
        activityLog.recordSignIn(id, AuthThrottle.clientIp(request));
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("token", jwt.issue(AccountType.ADMIN, id, request.getRequestURL().toString(), AccountType.ADMIN_TOKEN_TTL_MINUTES));
        data.put("admin", admins.resource(new Account(AccountType.ADMIN, id)));
        return success(data);
    }

    // PHP Admin::consumeTotpCode: 계정마다 15분에 10번까지, 한 번 쓴 시간 칸은 다시 받지 않는다. APP_KEY 가 없으면 로그인하지 못한다
    private void consumeTotpCode(long adminId, String encrypted, String code) {
        String key = "admin-totp|" + adminId;
        if (!counter.tryHit(key, 10, 900)) {
            throw new FailedException(TOTP_LOCKED);
        }
        Long step = Totp.matchedStep(crypt.decryptString(encrypted), code);
        boolean used = step != null && jdbc.sql("update admins set totp_last_step = :s where id = :id and totp_secret = :secret and (totp_last_step is null or totp_last_step < :s)")
                .param("s", step).param("id", adminId).param("secret", encrypted).update() == 1;
        if (!used) {
            Map<String, List<String>> errors = new LinkedHashMap<>();
            errors.put("code", List.of(TOTP_WRONG));
            throw new ValidationFailedException(errors);
        }
        counter.clear(key);
    }

    @PostMapping("/api/owner/sign-in")
    Map<String, Object> ownerSignIn(@RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        Rules rules = SignInController.newRules(body, Map.of("code", "헬스장 코드"), "code", "password", "keep_login");
        Map<String, String> names = Map.of("code", "헬스장 코드", "password", "비밀번호");
        string(rules, body, "code", names.get("code"), 20);
        string(rules, body, "password", names.get("password"), 500);
        rules.bool("keep_login");
        rules.validate();
        String code = rules.get("code").toUpperCase(java.util.Locale.ROOT).replaceAll("[^A-Z0-9]", "");
        List<Map<String, Object>> centers = jdbc.sql("select id, owner_id from centers where code = :c and deleted_at is null limit 1").param("c", code).query().listOfRows();
        List<Map<String, Object>> found = centers.isEmpty() ? List.of()
                : jdbc.sql("select id, password from owners where id = :id and deleted_at is null").param("id", centers.get(0).get("owner_id")).query().listOfRows();
        Long ownerId = found.isEmpty() ? null : ((Number) found.get(0).get("id")).longValue();
        String key = LoginThrottle.key("owner", ownerId, code, AuthThrottle.clientIp(request));
        String locked = throttle.lockedMessage(key);
        if (locked != null) {
            throw new FailedException(locked);
        }
        if (ownerId == null || !matches(rawPassword(body), (String) found.get(0).get("password"))) {
            throttle.hit(key);
            throw new FailedException(OWNER_FAILED);
        }
        throttle.clear(key);
        // 어느 지점 코드로 들어와도 같은 대표이고, 들어온 지점이 지금 센터가 된다 (바뀔 때만 updated_at 도 바뀐다)
        jdbc.sql("update owners set updated_at = if(center_id <=> :c, updated_at, :now), center_id = :c where id = :id")
                .param("c", centers.get(0).get("id")).param("now", LocalDateTime.now(Dates.SEOUL)).param("id", ownerId).update();
        boolean keep = rules.isTrue("keep_login") || List.of("on", "yes").contains(String.valueOf(rules.get("keep_login")));
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("token", jwt.issue(AccountType.OWNER, ownerId, request.getRequestURL().toString(), keep ? defaultTtl : SHORT_LOGIN_TTL_MINUTES));
        data.put("owner", owners.profile(new Account(AccountType.OWNER, ownerId), null));
        return success(data);
    }

    /**
     * 헬스장 코드 찾기: 대표자 휴대폰 인증을 마친 번호로 등록된 대표의 헬스장 이름과 코드를 알려 준다.
     * 코드는 인증한 번호의 주인에게만 보이고(인증이 먼저), 한 번 쓰면 인증이 사라진다. 등록 내역이 없어도 인증은 쓴 것으로 본다
     */
    @PostMapping("/api/owner/find-code")
    Map<String, Object> ownerFindCode(@RequestBody(required = false) Map<String, Object> body) {
        Rules rules = SignInController.newRules(body, Map.of("contact", "대표자 휴대폰"), "contact");
        SignInController.addContactRules(rules, body);
        rules.validate();
        String contact = rules.get("contact").replaceAll("[^0-9]", "");
        // 새로 생긴 경로라 이전 인증 기록 예외를 두지 않는다
        if (!auth.isVerified(AccountType.OWNER, contact) || !auth.hasVerificationToken(AccountType.OWNER, contact)) {
            throw new FailedException("휴대폰 인증을 완료해 주세요.");
        }
        List<Map<String, Object>> centers = tx.execute(s -> {
            if (!auth.consume(AccountType.OWNER, contact)) {
                return null;
            }
            return jdbc.sql("select c.name, c.code from centers c join owners o on o.id = c.owner_id and o.deleted_at is null where o.contact = :c and c.deleted_at is null order by c.id")
                    .param("c", contact).query().listOfRows();
        });
        if (centers == null) {
            throw new FailedException("휴대폰 인증을 완료해 주세요.");
        }
        if (centers.isEmpty()) {
            throw new FailedException("이 번호로 등록된 헬스장이 없어요.");
        }
        return success(Map.of("centers", centers));
    }

    /** PHP Owner\\AuthController::resetPassword — 헬스장 코드와 대표자 휴대폰 인증으로 비밀번호를 바꾼다. 바꾼 시각을 남겨 그 전에 발급한 토큰을 막는다 */
    @PostMapping("/api/owner/password-reset")
    Map<String, Object> ownerResetPassword(@RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        Rules rules = SignInController.newRules(body, Map.of("code", "헬스장 코드", "contact", "대표자 휴대폰"), "code", "contact", "password");
        string(rules, body, "code", "헬스장 코드", 20);
        SignInController.addContactRules(rules, body);
        Object rawPw = body == null ? null : body.get("password");
        rules.required("password");
        if (rawPw != null) {
            // string, regex, confirmed 는 각각 따로 검사한다 (숫자 비밀번호는 string 과 regex 둘 다 실패)
            String pw = rawPw.toString();   // 비밀번호는 앞뒤 공백도 그대로
            if (!(rawPw instanceof String)) {
                rules.addErrorAlso("password", "비밀번호", ":attribute(은)는 문자열이어야 합니다.");
            }
            // regex 규칙은 문자열이나 숫자가 아니면 바로 실패한다. 바이트 단위 판정은 PasswordRule (PHP preg_match)
            if (!(rawPw instanceof String || rawPw instanceof Number) || !PasswordRule.matches(pw)) {
                rules.addErrorAlso("password", "비밀번호", ":attribute 형식이 올바르지 않습니다.");
            }
            Object confirm = body.get("password_confirmation");
            if (confirm == null || !pw.equals(confirm.toString())) {
                rules.addErrorAlso("password", "비밀번호", ":attribute 확인이 일치하지 않습니다.");
            }
        }
        rules.validate();
        String contact = rules.get("contact").replaceAll("[^0-9]", "");
        // 인증부터 본다. 인증하지 않은 사람이 코드와 휴대폰 짝을 맞춰 보며 대표 휴대폰을 알아내지 못하게 한다
        if (!auth.isVerified(AccountType.OWNER, contact)) {
            throw new FailedException("휴대폰 인증을 완료해 주세요.");
        }
        String code = rules.get("code").toUpperCase(java.util.Locale.ROOT).replaceAll("[^A-Z0-9]", "");
        List<Map<String, Object>> centers = jdbc.sql("select id, code, owner_id from centers where code = :c and deleted_at is null limit 1").param("c", code).query().listOfRows();
        List<Map<String, Object>> found = centers.isEmpty() ? List.of()
                : jdbc.sql("select id, contact from owners where id = :id and deleted_at is null").param("id", centers.get(0).get("owner_id")).query().listOfRows();
        if (found.isEmpty() || !contact.equals(found.get(0).get("contact"))) {
            throw new FailedException("헬스장 코드와 대표자 휴대폰이 맞지 않습니다.");
        }
        long ownerId = ((Number) found.get(0).get("id")).longValue();
        Boolean changed = tx.execute(s -> {
            if (!auth.consume(AccountType.OWNER, contact)) {
                return false;
            }
            LocalDateTime now = LocalDateTime.now(Dates.SEOUL);
            jdbc.sql("update owners set password = :p, password_changed_at = :now, updated_at = :now where id = :id")
                    .param("p", new BCryptPasswordEncoder(12).encode((String) body.get("password"))).param("now", now).param("id", ownerId).update();
            return true;
        });
        if (!Boolean.TRUE.equals(changed)) {
            throw new FailedException("휴대폰 인증을 완료해 주세요.");
        }
        // 잠긴 로그인을 비밀번호를 바꿔 풀 수 있게 한다 (이 요청의 IP 것만)
        throttle.clear(LoginThrottle.key("owner", ownerId, String.valueOf(centers.get(0).get("code")), AuthThrottle.clientIp(request)));
        return success(null);
    }

    // required, string, max:N. 숫자 같은 글자가 아닌 값은 문자열 규칙 실패
    private static void string(Rules rules, Map<String, Object> body, String field, String label, int max) {
        Object raw = body == null ? null : body.get(field);
        if (raw != null && !(raw instanceof String)) {
            rules.addError(field, label, ":attribute(은)는 문자열이어야 합니다.");
        } else {
            rules.required(field).string(field, max);
        }
    }

    // Rules 는 앞뒤 공백을 지운 값을 주지만 비밀번호는 입력한 그대로 확인한다 (PHP 의 TrimStrings 는 password 를 건드리지 않는다)
    private static String rawPassword(Map<String, Object> body) {
        return body.get("password").toString();
    }

    // bcrypt 는 72바이트까지만 본다 (PHP 와 같게 자른다)
    private boolean matches(String raw, String hash) {
        byte[] b = raw.getBytes(StandardCharsets.UTF_8);
        String cut = b.length > 72 ? new String(b, 0, 72, StandardCharsets.ISO_8859_1) : raw;
        try {
            return hash != null && (b.length > 72 ? bcrypt.matches(new String(b, 0, 72, StandardCharsets.UTF_8), hash) : bcrypt.matches(cut, hash));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static Map<String, Object> success(Object data) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", data);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }
}
