package kr.co.prot.api.auth;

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
import kr.co.prot.api.common.PasswordRule;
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
 * - 코드(POST /api/admin/password-reset/code): 같은 이메일은 1시간에 5번. 계정이 있으면 새 인증번호(10분)를 만들어 해시로만 들고(응답 전에 이전 번호를 바꾼다) 메일로 보낸다.
 *   없는 이메일도 같은 응답이고 번호와 해시를 똑같이 만들어 시간으로 계정이 있는지 드러나지 않는다. 느린 SMTP 발송만 응답 뒤로 둔다.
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

    private record Code(String hash, long expiresAtMs) {
    }

    private final JdbcClient jdbc;
    private final RateCounter rates;
    private final Mailer mailer;
    private final kr.co.prot.api.admin.AdminActivityLog activityLog;
    private final String appName;
    private final long codeMillis;
    private final BCryptPasswordEncoder bcrypt = new BCryptPasswordEncoder(10);
    private final String dummyHash = bcrypt.encode("dummy");
    private final ConcurrentHashMap<Long, Code> codes = new ConcurrentHashMap<>();
    // 느린 SMTP 발송만 응답 뒤로 둔다 (번호 만들기와 바꾸기는 응답 전에 끝난다). 한 통이 늦어도 다른 통이 밀리지 않게 여러 개
    private final ThreadPoolExecutor mailers = newMailers();

    public AdminPasswordResetController(JdbcClient jdbc, RateCounter rates, Mailer mailer, @Value("${prot.app-name:Laravel}") String appName,
                                        @Value("${prot.admin-reset.code-minutes:10}") long codeMinutes, kr.co.prot.api.admin.AdminActivityLog activityLog) {
        this.jdbc = jdbc;
        this.activityLog = activityLog;
        this.rates = rates;
        this.mailer = mailer;
        this.appName = appName;
        this.codeMillis = codeMinutes * 60_000L;   // 인증번호 유효 시간 (PHP 10분). 시험에서만 바꾼다
    }

    private static ThreadPoolExecutor newMailers() {
        ThreadPoolExecutor e = new ThreadPoolExecutor(4, 4, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(200), r -> {
            Thread t = new Thread(r, "admin-reset-mail");
            t.setDaemon(true);
            return t;
        }, (r, ex) -> log.error("관리자 비밀번호 찾기 메일 대기열이 가득 차 보내지 못했습니다."));
        e.allowCoreThreadTimeOut(true);
        return e;
    }

    @PostMapping("/api/admin/password-reset/code")
    Map<String, Object> store(@RequestBody(required = false) Map<String, Object> body) {
        Rules rules = SignInController.newRules(body, "email");
        email(rules, body);
        rules.validate();
        String email = rules.get("email").toLowerCase(Locale.ROOT);
        String key = "admin-password-code:" + email;
        // RateLimiter::attempt — 한도 안이면 세고 진행한다
        reserve(key);
        List<Map<String, Object>> found = jdbc.sql("select id, email from admins where email = :e and deleted_at is null limit 1").param("e", email).query().listOfRows();
        // 계정이 있든 없든 같은 일을 한다 (번호와 해시를 만든다). 응답 시간으로 계정이 있는지 새지 않게 하고, 있으면 응답 전에 이전 번호를 바꿔 둔다
        String code = String.valueOf(100000 + RANDOM.nextInt(900000));
        String hash = bcrypt.encode(code);
        if (!found.isEmpty()) {
            long id = ((Number) found.get(0).get("id")).longValue();
            String to = (String) found.get(0).get("email");
            codes.put(id, new Code(hash, System.currentTimeMillis() + codeMillis));
            if (codes.size() > 10_000) {
                long now = System.currentTimeMillis();
                codes.values().removeIf(c -> c.expiresAtMs <= now);
            }
            mailers.execute(() -> send(to, code));
        }
        return success();
    }

    @PostMapping("/api/admin/password-reset")
    Map<String, Object> update(@RequestBody(required = false) Map<String, Object> body, jakarta.servlet.http.HttpServletRequest request) {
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
            // regex 규칙은 문자열이나 숫자가 아니면 바로 실패 (바이트 단위 판정은 PasswordRule)
            if (!(rawPw instanceof String || rawPw instanceof Number) || !PasswordRule.matches(pw)) {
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
        // 먼저 세고 비교한다. 맞으면 지운다
        reserve(failKey);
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
            throw new FailedException(WRONG_CODE);
        }
        rates.clear(failKey);
        LocalDateTime now = LocalDateTime.now(Dates.SEOUL);
        jdbc.sql("update admins set password = :p, password_changed_at = :now, updated_at = :now where id = :id")
                .param("p", "$2y$" + bcrypt.encode((String) rawPw).substring(4)).param("now", now).param("id", id).update();
        activityLog.recordPasswordReset(id, AuthThrottle.clientIp(request));
        return success();
    }

    /** 한도 확인과 세기를 한 번에 한다 */
    private void reserve(String key) {
        synchronized (rates) {
            if (rates.tooMany(key, MAX_PER_HOUR)) {
                throw new FailedException(TOO_MANY);
            }
            rates.hit(key, HOUR_SECONDS);
        }
    }

    // required, email, max:254 (email 규칙에는 string 규칙이 없다. 글자가 아닌 값은 형식 오류다)
    private static void email(Rules rules, Map<String, Object> body) {
        rules.required("email").string("email", 254);
        if (rules.filled("email") && !rules.hasError("email") && (!(body.get("email") instanceof String) || !PasswordLoginController.EMAIL.matcher(rules.get("email")).matches())) {
            rules.addError("email", "이메일", ":attribute(은)는 이메일 형태여야 합니다.");
        }
    }

    /** 응답 뒤에 메일만 보낸다. 실패해도 응답은 바뀌지 않는다 (PHP 처럼 로그만) */
    private void send(String to, String code) {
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
