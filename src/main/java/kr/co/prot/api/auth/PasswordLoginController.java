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
    private static final long SHORT_LOGIN_TTL_MINUTES = 1440;
    private static final java.util.regex.Pattern EMAIL = java.util.regex.Pattern.compile("^[A-Za-z0-9.!#$%&'*+/=?^_`{|}~-]+@[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?(?:\\.[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?)+$");

    private final JdbcClient jdbc;
    private final JwtIssuer jwt;
    private final LoginThrottle throttle;
    private final BCryptPasswordEncoder bcrypt = new BCryptPasswordEncoder();
    private final OwnerAccountController owners;
    private final AdminCenterController admins;
    private final long defaultTtl;

    public PasswordLoginController(JdbcClient jdbc, JwtIssuer jwt, LoginThrottle throttle, OwnerAccountController owners, AdminCenterController admins,
                                   @org.springframework.beans.factory.annotation.Value("${prot.jwt.ttl:43200}") long defaultTtl) {
        this.jdbc = jdbc;
        this.jwt = jwt;
        this.throttle = throttle;
        this.owners = owners;
        this.admins = admins;
        this.defaultTtl = defaultTtl;
    }

    @PostMapping("/api/admin/login")
    Map<String, Object> adminLogin(@RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        Rules rules = SignInController.newRules(body, "email", "password");
        // email 규칙에는 string 규칙이 없다. 글자가 아닌 값은 형식 오류다
        rules.required("email").string("email", 254);
        if (rules.filled("email") && !rules.hasError("email") && (!(body.get("email") instanceof String) || !EMAIL.matcher(rules.get("email")).matches())) {
            rules.addError("email", "이메일", ":attribute(은)는 이메일 형태여야 합니다.");
        }
        string(rules, body, "password", "비밀번호", 500);
        rules.validate();
        String email = rules.get("email");
        List<Map<String, Object>> found = jdbc.sql("select id, password from admins where email = :e and deleted_at is null limit 1").param("e", email).query().listOfRows();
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
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("token", jwt.issue(AccountType.ADMIN, id, request.getRequestURL().toString(), defaultTtl));
        data.put("admin", admins.resource(new Account(AccountType.ADMIN, id)));
        return success(data);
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
