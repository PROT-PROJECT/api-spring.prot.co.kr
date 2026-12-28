package kr.co.prot.api.auth;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.Mailer;
import kr.co.prot.api.common.Rules;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * PHP Api\AdminPasswordResetController — 관리자 비밀번호 찾기. 휴대폰이 없는 관리자는 메일로 6자리 인증번호를 받는다.
 * - 코드(POST /api/admin/password-reset/code): 같은 이메일은 1시간에 5번. 계정이 있으면 새 인증번호(10분)를 만들어 해시로만 들고 메일로 보낸다.
 *   없는 이메일도 같은 응답이고, 해시 만들기와 메일은 응답 뒤에 해서 응답 시간으로 계정이 있는지 드러나지 않는다 (PHP 는 해시를 응답 전에 만든다).
 * - 변경(POST /api/admin/password-reset): 틀린 횟수는 이메일마다 1시간에 5번까지 (인증번호를 새로 받아도 이어서 센다). 맞으면 비밀번호와 변경 시각을 바꾸고 예전 토큰이 막힌다.
 * 인증번호, 비밀번호, 이메일은 로그와 응답에 남기지 않는다.
 * ponytail: 인증번호와 횟수는 서버 메모리 (PHP 는 파일 캐시라 서로 보이지 않고, 재시작하면 비워진다). 서버를 여러 대로 늘리면 DB 나 Redis 로
 */
@RestController
public class AdminPasswordResetController {

    private static final Logger log = LoggerFactory.getLogger(AdminPasswordResetController.class);
    static final String WRONG_CODE = "인증번호가 맞지 않거나 만료됐습니다.";
    static final String TOO_MANY = "요청이 많습니다. 1시간 뒤 다시 시도해주세요.";
    private static final int MAX_PER_HOUR = 5;
    private static final int HOUR_SECONDS = 3600;
    private static final SecureRandom RANDOM = new SecureRandom();
    // PHP Regex::PASSWORD_RULE
    private static final java.util.regex.Pattern PASSWORD = java.util.regex.Pattern.compile("^(?:(?=.*[a-z])(?=.*[A-Z])(?=.*\\d)|(?=.*[a-z])(?=.*[A-Z])(?=.*[\\W_])|(?=.*[a-z])(?=.*\\d)(?=.*[\\W_])|(?=.*[A-Z])(?=.*\\d)(?=.*[\\W_])).{8,16}$");

    private record Code(String hash, long expiresAtMs) {
    }

    private final JdbcClient jdbc;
    private final RateCounter rates;
    private final Mailer mailer;
    private final String appName;
    private final long codeMillis;
    private final BCryptPasswordEncoder bcrypt = new BCryptPasswordEncoder(10);
    private final String dummyHash = bcrypt.encode("dummy");
    private final ConcurrentHashMap<Long, Code> codes = new ConcurrentHashMap<>();
    private final ThreadPoolExecutor after = new ThreadPoolExecutor(1, 2, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(200), r -> {
        Thread t = new Thread(r, "admin-reset-mail");
        t.setDaemon(true);
        return t;
    }, (r, ex) -> log.error("관리자 비밀번호 찾기 메일 대기열이 가득 차 보내지 못했습니다."));

    public AdminPasswordResetController(JdbcClient jdbc, RateCounter rates, Mailer mailer, @Value("${prot.app-name:Laravel}") String appName,
                                        @Value("${prot.admin-reset.code-minutes:10}") long codeMinutes) {
        this.jdbc = jdbc;
        this.rates = rates;
        this.mailer = mailer;
        this.appName = appName;
        this.codeMillis = codeMinutes * 60_000L;   // 인증번호 유효 시간 (PHP 10분). 시험에서만 바꾼다
    }

    @PostMapping("/api/admin/password-reset/code")
    Map<String, Object> store(@RequestBody(required = false) Map<String, Object> body) {
        Rules rules = SignInController.newRules(body, "email");
        email(rules, body);
        rules.validate();
        String email = rules.get("email").toLowerCase(Locale.ROOT);
        String key = "admin-password-code:" + email;
        // RateLimiter::attempt — 한도 안이면 세고 진행한다
        if (rates.tooMany(key, MAX_PER_HOUR)) {
            throw new FailedException(TOO_MANY);
        }
        rates.hit(key, HOUR_SECONDS);
        List<Map<String, Object>> found = jdbc.sql("select id, email from admins where email = :e and deleted_at is null limit 1").param("e", email).query().listOfRows();
        if (!found.isEmpty()) {
            long id = ((Number) found.get(0).get("id")).longValue();
            String to = (String) found.get(0).get("email");
            after.execute(() -> issue(id, to));
        }
        return success();
    }

    @PostMapping("/api/admin/password-reset")
    Map<String, Object> update(@RequestBody(required = false) Map<String, Object> body) {
        Rules rules = SignInController.newRules(body, "email", "code", "password");
        email(rules, body);
        rules.required("code");
        if (rules.filled("code") && !rules.get("code").matches("\\d{6}")) {
            rules.addError("code", "인증번호", ":attribute(은)는 6자리 숫자여야 합니다.");
        }
        Object rawPw = body == null ? null : body.get("password");
        rules.required("password");
        if (rawPw != null) {
            // string, regex, confirmed 는 각각 따로 검사한다 (숫자 비밀번호는 string 과 regex 둘 다 실패). 비밀번호는 앞뒤 공백도 그대로 본다
            String pw = rawPw.toString();
            if (!(rawPw instanceof String)) {
                rules.addErrorAlso("password", "비밀번호", ":attribute(은)는 문자열이어야 합니다.");
            }
            // PHP 는 바이트로 본다 (글자 수가 아니라 UTF-8 바이트 8~16). regex 규칙은 문자열이나 숫자가 아니면 바로 실패
            if (!(rawPw instanceof String || rawPw instanceof Number) || !PASSWORD.matcher(new String(pw.getBytes(StandardCharsets.UTF_8), StandardCharsets.ISO_8859_1)).matches()) {
                rules.addErrorAlso("password", "비밀번호", ":attribute 형식이 올바르지 않습니다.");
            }
            Object confirm = body.get("password_confirmation");
            if (confirm == null || !pw.equals(confirm.toString())) {
                rules.addErrorAlso("password", "비밀번호", ":attribute 확인이 일치하지 않습니다.");
            }
        }
        rules.validate();
        String email = rules.get("email").toLowerCase(Locale.ROOT);
        // 틀린 횟수는 인증번호를 새로 받아도 이어서 센다
        String failKey = "admin-password-fail:" + email;
        if (rates.tooMany(failKey, MAX_PER_HOUR)) {
            throw new FailedException(TOO_MANY);
        }
        List<Map<String, Object>> found = jdbc.sql("select id from admins where email = :e and deleted_at is null limit 1").param("e", email).query().listOfRows();
        Long id = found.isEmpty() ? null : ((Number) found.get(0).get("id")).longValue();
        Code code = id == null ? null : codes.get(id);
        if (code != null && code.expiresAtMs <= System.currentTimeMillis()) {
            codes.remove(id, code);
            code = null;
        }
        String given = rules.get("code");
        // 계정이나 인증번호가 없어도 같은 시간이 걸리게 해시를 한 번 비교한다
        boolean ok = bcrypt.matches(given, code != null ? code.hash : dummyHash) && code != null;
        // 같은 인증번호를 동시에 두 번 쓰지 못하게 지우는 쪽이 이긴다
        if (!ok || !codes.remove(id, code)) {
            rates.hit(failKey, HOUR_SECONDS);
            throw new FailedException(WRONG_CODE);
        }
        rates.clear(failKey);
        LocalDateTime now = LocalDateTime.now(Dates.SEOUL);
        jdbc.sql("update admins set password = :p, password_changed_at = :now, updated_at = :now where id = :id")
                .param("p", "$2y$" + bcrypt.encode((String) rawPw).substring(4)).param("now", now).param("id", id).update();
        return success();
    }

    // required, email, max:254 (email 규칙에는 string 규칙이 없다. 글자가 아닌 값은 형식 오류다)
    private static void email(Rules rules, Map<String, Object> body) {
        rules.required("email").string("email", 254);
        if (rules.filled("email") && !rules.hasError("email") && (!(body.get("email") instanceof String) || !PasswordLoginController.EMAIL.matcher(rules.get("email")).matches())) {
            rules.addError("email", "이메일", ":attribute(은)는 이메일 형태여야 합니다.");
        }
    }

    /** 응답 뒤에: 인증번호를 만들어 해시만 보관하고 메일로 보낸다. 메일이 실패해도 응답은 바뀌지 않는다 (PHP 처럼 로그만) */
    private void issue(long adminId, String to) {
        String code = String.valueOf(100000 + RANDOM.nextInt(900000));
        codes.put(adminId, new Code(bcrypt.encode(code), System.currentTimeMillis() + codeMillis));
        if (codes.size() > 10_000) {
            long now = System.currentTimeMillis();
            codes.values().removeIf(c -> c.expiresAtMs <= now);
        }
        try {
            mailer.send(to, "[" + appName + "] 인증번호 안내", "인증번호: " + code);
        } catch (RuntimeException e) {
            log.error("메일 전송 실패 (관리자 비밀번호 찾기): {}", e.getMessage());
        }
    }

    private static Map<String, Object> success() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", null);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }
}
