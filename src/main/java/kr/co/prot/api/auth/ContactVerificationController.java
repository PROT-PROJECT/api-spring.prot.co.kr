package kr.co.prot.api.auth;

import jakarta.servlet.http.HttpServletRequest;
import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.Rules;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * PHP Api\ContactVerificationController (회원), Trainer\, Owner\ — 휴대폰 인증번호 발송과 확인. 인증은 계정 표(user, trainer, owner)마다 따로 둔다.
 * 운영(prot.environment=prod)에서만 문자로 보낸다. local, dev 로 지정한 곳만 123456 고정이고, 그 밖(값 없음 포함)은 새로 만든다
 * (스토어 심사용 번호는 어느 환경이든 REVIEW_CODE, 문자 없음).
 * 횟수 제한: 발송 IP 당 1분 10번, 운영은 하루 번호당 10번과 IP 당 200번 (RateCounter, 서버 메모리)
 */
@RestController
public class ContactVerificationController {

    private static final int CODE_TTL_MINUTES = 3;
    private static final int MAX_ATTEMPTS = 5;
    private static final int MAX_SENDS_PER_MINUTE = 10;
    private static final int MAX_SENDS_PER_DAY_BY_CONTACT = 10;
    private static final int MAX_SENDS_PER_DAY_BY_IP = 200;

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final RateCounter counter;
    private final SmsSender sms;
    private final boolean prod;
    private final boolean fixedCode;
    private final List<String> reviewContacts;
    private final String reviewCode;
    private final SecureRandom random = new SecureRandom();

    public ContactVerificationController(JdbcClient jdbc, TransactionTemplate tx, RateCounter counter, SmsSender sms,
                                         @Value("${prot.environment:}") String environment,
                                         @Value("${prot.review.contacts:}") String reviewContacts, @Value("${prot.review.code:}") String reviewCode) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.counter = counter;
        this.sms = sms;
        this.prod = "prod".equals(environment);
        this.fixedCode = "local".equals(environment) || "dev".equals(environment);
        this.reviewContacts = Arrays.stream(reviewContacts.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList();
        this.reviewCode = reviewCode;
    }

    @PostMapping("/api/contact-verifications")
    Map<String, Object> userStore(@RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        return store(AccountType.USER, body, request);
    }

    @PostMapping("/api/trainer/contact-verifications")
    Map<String, Object> trainerStore(@RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        return store(AccountType.TRAINER, body, request);
    }

    @PostMapping("/api/owner/contact-verifications")
    Map<String, Object> ownerStore(@RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        return store(AccountType.OWNER, body, request);
    }

    @PostMapping("/api/contact-verifications/verify")
    Map<String, Object> userVerify(@RequestBody(required = false) Map<String, Object> body) {
        return verify(AccountType.USER, body);
    }

    @PostMapping("/api/trainer/contact-verifications/verify")
    Map<String, Object> trainerVerify(@RequestBody(required = false) Map<String, Object> body) {
        return verify(AccountType.TRAINER, body);
    }

    @PostMapping("/api/owner/contact-verifications/verify")
    Map<String, Object> ownerVerify(@RequestBody(required = false) Map<String, Object> body) {
        return verify(AccountType.OWNER, body);
    }

    private Map<String, Object> store(AccountType type, Map<String, Object> body, HttpServletRequest request) {
        Rules rules = SignInController.newRules(body, "contact");
        SignInController.addContactRules(rules, body);
        rules.validate();
        String contact = rules.get("contact").replace("-", "");
        String ip = AuthThrottle.clientIp(request);

        // 한도 확인과 세기를 한 번에 한다
        synchronized (counter) {
            String limiterKey = "contact-verification:" + ip;
            if (counter.tooMany(limiterKey, MAX_SENDS_PER_MINUTE)) {
                throw new FailedException("잠시 후 다시 시도해주세요.");
            }
            // 하루 한도는 문자가 실제로 나가는 운영에서만 본다. 번호 한도는 세 앱을 합쳐 센다
            Map<String, Integer> daily = new LinkedHashMap<>();
            if (prod) {
                daily.put("contact-verification-day:contact:" + contact, MAX_SENDS_PER_DAY_BY_CONTACT);
                daily.put("contact-verification-day:ip:" + ip, MAX_SENDS_PER_DAY_BY_IP);
            }
            for (var e : daily.entrySet()) {
                if (counter.tooMany(e.getKey(), e.getValue())) {
                    throw new FailedException("하루에 받을 수 있는 인증번호 횟수를 초과했습니다. 내일 다시 시도해주세요.");
                }
            }
            counter.hit(limiterKey, 60);
            daily.keySet().forEach(k -> counter.hit(k, 60 * 60 * 24));
        }

        boolean review = !reviewCode.isEmpty() && reviewContacts.contains(contact);
        String code = review ? reviewCode : fixedCode ? "123456" : String.valueOf(100000 + random.nextInt(900000));
        try {
            tx.executeWithoutResult(s -> {
                LocalDateTime now = LocalDateTime.now(Dates.SEOUL);
                jdbc.sql("insert into contact_verifications (contact, account_type, code, ip, attempts, expires_at, verified_at, created_at, updated_at) values (:c, :t, :code, :ip, 0, :exp, null, :now, :now) "
                                + "on duplicate key update code = values(code), ip = values(ip), attempts = 0, expires_at = values(expires_at), verified_at = null, token_hash = null, updated_at = values(updated_at)")
                        .param("c", contact).param("t", type.morph()).param("code", code).param("ip", ip)
                        .param("exp", now.plusMinutes(CODE_TTL_MINUTES)).param("now", now).update();
                if (prod && !review) {
                    sms.send(List.of(contact), "[PROT] 인증번호는 " + code + "입니다. " + CODE_TTL_MINUTES + "분 안에 입력해주세요.");
                }
            });
        } catch (SmsSender.SmsException e) {
            throw new FailedException(e.getMessage());
        }
        return success();
    }

    private Map<String, Object> verify(AccountType type, Map<String, Object> body) {
        Rules rules = SignInController.newRules(body, "contact", "code");
        SignInController.addContactRules(rules, body);
        Object rawCode = body == null ? null : body.get("code");
        if (rawCode != null && !(rawCode instanceof String)) {
            rules.addError("code", "인증번호", ":attribute(은)는 문자열이어야 합니다.");
        } else {
            rules.required("code").string("code", 10);
        }
        rules.validate();
        String contact = rules.get("contact").replace("-", "");
        List<Map<String, Object>> rows = jdbc.sql("select * from contact_verifications where contact = :c and account_type = :t").param("c", contact).param("t", type.morph()).query().listOfRows();
        if (rows.isEmpty()) {
            throw new FailedException("유효하지 않은 인증번호입니다.");
        }
        Map<String, Object> v = rows.get(0);
        Object expires = v.get("expires_at");
        LocalDateTime expiresAt = expires instanceof java.sql.Timestamp t ? t.toLocalDateTime() : expires instanceof LocalDateTime l ? l : null;
        if (expiresAt != null && expiresAt.isBefore(LocalDateTime.now(Dates.SEOUL))) {
            throw new FailedException("인증번호가 만료되었습니다. 다시 발송해주세요.");
        }
        // 시도 횟수 확인과 세기를 한 번에 한다
        int claimed = jdbc.sql("update contact_verifications set attempts = attempts + 1, updated_at = :now where id = :id and attempts < :max")
                .param("now", LocalDateTime.now(Dates.SEOUL)).param("id", v.get("id")).param("max", MAX_ATTEMPTS).update();
        if (claimed == 0) {
            throw new FailedException("입력 횟수를 초과했습니다. 인증번호를 다시 발송해주세요.");
        }
        // 글자를 그대로 비교한다 (rules.get 은 앞뒤 공백을 지운 값이라 원본을 쓴다)
        if (!v.get("code").toString().equals(rules.get("code"))) {
            throw new FailedException("유효하지 않은 인증번호입니다.");
        }
        // 맞은 인증번호는 시도 횟수에 넣지 않는다
        LocalDateTime now = LocalDateTime.now(Dates.SEOUL);
        // 확인값은 SHA-256 만 저장한다 (PHP 와 같게)
        byte[] bytes = new byte[30];
        random.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        jdbc.sql("update contact_verifications set verified_at = :now, attempts = :a, token_hash = :h, updated_at = :now where id = :id")
                .param("now", now).param("a", v.get("attempts")).param("h", SignInController.tokenHash(token)).param("id", v.get("id")).update();
        Map<String, Object> body2 = success();
        body2.put("data", Map.of("verification_token", token));
        return body2;
    }

    private static Map<String, Object> success() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", null);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }
}
