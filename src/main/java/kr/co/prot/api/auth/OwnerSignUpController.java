package kr.co.prot.api.auth;

import jakarta.servlet.http.HttpServletRequest;
import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.PasswordRule;
import kr.co.prot.api.common.Rules;
import kr.co.prot.api.owner.OwnerAccountController;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * PHP Owner\AuthController::verifyBusinessNumber, ::signUp 과 Owner\CenterController::store (지점 추가).
 * 센터를 만들 때 헬스장 코드, 체크인 코드, 운영·상담 시간 16줄, 이용요금 구독을 같이 만든다 (Center 모델과 생성 이벤트)
 */
@RestController
public class OwnerSignUpController {

    private static final String ALREADY_REGISTERED = "이미 등록된 센터입니다.";
    private static final String EMAIL_TAKEN = "이미 사용 중인 이메일입니다.";
    private static final String CODE_CHARACTERS = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
    private static final String ALNUM = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
    private static final Map<String, String> NAMES = Map.of("contact", "대표자 휴대폰", "name", "대표자 이름", "agrees.privacy", "개인정보 수집 및 이용",
            "center_name", "헬스장 이름", "business_number", "사업자 등록번호", "address", "주소", "latitude", "위도", "longitude", "경도", "opened_on", "개업일");
    // CenterHour::DEFAULT_HOURS: 요일, 시작, 끝, 휴무
    private static final String[][] HOURS = {
            {"MON", "06:00", "23:00", "0"}, {"TUE", "06:00", "23:00", "0"}, {"WED", "06:00", "23:00", "0"}, {"THU", "06:00", "23:00", "0"},
            {"FRI", "06:00", "23:00", "0"}, {"SAT", "08:00", "20:00", "0"}, {"SUN", "09:00", "18:00", "0"}, {"HOLIDAY", "09:00", "18:00", "1"}};

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final SignInController auth;
    private final BusinessNumberChecker checker;
    private final JwtIssuer jwt;
    private final OwnerAccountController owners;
    private final long defaultTtl;
    private final boolean billingEnabled;
    private final Integer defaultMonthlyPrice;
    private final SecureRandom random = new SecureRandom();

    public OwnerSignUpController(JdbcClient jdbc, TransactionTemplate tx, SignInController auth, BusinessNumberChecker checker, JwtIssuer jwt, OwnerAccountController owners,
                                 @Value("${prot.jwt.ttl:43200}") long defaultTtl, @Value("${TOSS_BILLING_SECRET_KEY:}") String billingKey,
                                 @Value("${SUBSCRIPTION_DEFAULT_MONTHLY_PRICE:}") String monthlyPrice) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.auth = auth;
        this.checker = checker;
        this.jwt = jwt;
        this.owners = owners;
        this.defaultTtl = defaultTtl;
        this.billingEnabled = billingKey != null && !billingKey.isBlank();
        this.defaultMonthlyPrice = monthlyPrice == null || monthlyPrice.isBlank() ? null : Integer.valueOf(monthlyPrice.trim());
    }

    @PostMapping("/api/owner/business-numbers/verify")
    Map<String, Object> verify(@RequestBody(required = false) Map<String, Object> body) {
        Rules rules = rules(body, "business_number");
        businessNumber(rules, body);
        rules.validate();
        String rejected = checker.rejectedMessage(rules.get("business_number"));
        if (rejected != null) {
            throw new FailedException(rejected);
        }
        return success(null);
    }

    @PostMapping("/api/owner/sign-up")
    Map<String, Object> signUp(@RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        Rules rules = rules(body, "center_name", "business_number", "contact", "opened_on", "address", "latitude", "longitude", "name", "email", "password");
        centerRules(rules, body);
        contact(rules, body);
        openedOn(rules, body);
        string(rules, body, "name", 50);
        // 이메일은 받지 않아도 된다. 규칙 순서: email, max (각각 따로 검사해 둘 다 실패하면 오류가 2개)
        if (rules.filled("email")) {
            if (!(body.get("email") instanceof String) || !PasswordLoginController.EMAIL.matcher(rules.get("email")).matches() || rules.get("email").indexOf('@') > 64) {
                rules.addErrorAlso("email", "이메일", ":attribute(은)는 이메일 형태여야 합니다.");
            }
            if (rules.get("email").codePointCount(0, rules.get("email").length()) > 254) {
                rules.addErrorAlso("email", "이메일", ":attribute(은)는 254자를 초과할 수 없습니다.");
            }
        }
        password(rules, body);
        accepted(rules, body, "terms", "서비스 이용약관");
        accepted(rules, body, "privacy", "개인정보 수집 및 이용");
        rules.validate();
        String contact = rules.get("contact").replaceAll("[^0-9]", "");
        // 빈 값은 null 로 저장한다. 빈 문자열은 unique 에 걸린다
        String email = rules.filled("email") ? rules.get("email") : null;
        if (!auth.isVerified(AccountType.OWNER, contact)) {
            throw new FailedException("휴대폰 인증을 완료해 주세요.");
        }
        String rejected = joinBlockedMessage(contact);
        if (rejected == null) {
            rejected = checker.rejectedMessage(rules.get("business_number"));
        }
        if (rejected == null) {
            rejected = checker.mismatchMessage(rules.get("business_number"), rules.get("name"), rules.get("opened_on"));
        }
        if (rejected == null && alreadyRegistered(rules)) {
            rejected = ALREADY_REGISTERED;
        }
        if (rejected == null && email != null && jdbc.sql("select count(*) from owners where email = :e").param("e", email).query(Long.class).single() > 0) {
            rejected = EMAIL_TAKEN;
        }
        if (rejected != null) {
            throw new FailedException(rejected);
        }
        Long id;
        try {
            id = tx.execute(s -> {
                if (!auth.consume(AccountType.OWNER, contact)) {
                    return null;
                }
                LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
                GeneratedKeyHolder keys = new GeneratedKeyHolder();
                jdbc.sql("insert into owners (name, contact, email, password, terms_agreed_at, created_at, updated_at) values (:n, :c, :e, :p, :now, :now, :now)")
                        .param("n", rules.get("name")).param("c", contact).param("e", email)
                        .param("p", new BCryptPasswordEncoder(12).encode((String) body.get("password"))).param("now", now).update(keys);
                long ownerId = keys.getKey().longValue();
                String platform = request.getHeader("X-Client-Platform");
                jdbc.sql("insert into consent_records (account_type, account_id, document, version, platform, agreed_at, created_at, updated_at) values ('owner', :id, 'OWNER_TERMS', :v, :p, :now, :now, :now)")
                        .param("id", ownerId).param("v", kr.co.prot.api.common.ConsentVersions.of("OWNER_TERMS"))
                        .param("p", platform != null && java.util.List.of("IOS", "ANDROID", "WEB").contains(platform) ? platform : null, java.sql.Types.VARCHAR).param("now", now).update();
                addCenter(ownerId, rules, now);
                return ownerId;
            });
        } catch (DuplicateKeyException e) {
            if (String.valueOf(e.getMessage()).contains("owners_email_unique")) {
                throw new FailedException(EMAIL_TAKEN);
            }
            throw e;
        }
        if (id == null) {
            throw new FailedException("휴대폰 인증을 완료해 주세요.");
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("token", jwt.issue(AccountType.OWNER, id, request.getRequestURL().toString(), defaultTtl));
        data.put("owner", owners.profile(new Account(AccountType.OWNER, id), null));
        return success(data);
    }

    /** 지점 추가: 사업자 상태를 확인하고 센터를 만들어 지금 센터로 바꾼다 */
    @PostMapping("/api/owner/centers")
    Map<String, Object> addBranch(@RequestBody(required = false) Map<String, Object> body) {
        Rules rules = rules(body, "center_name", "business_number", "address", "latitude", "longitude");
        centerRules(rules, body);
        rules.requiredWith("latitude", "longitude").requiredWith("longitude", "latitude");
        rules.validate();
        String rejected = checker.rejectedMessage(rules.get("business_number"));
        if (rejected != null) {
            throw new FailedException(rejected);
        }
        if (alreadyRegistered(rules)) {
            throw new FailedException(ALREADY_REGISTERED);
        }
        Account owner = kr.co.prot.api.auth.CurrentAccount.get().orElseThrow();
        // 두 탭에서 동시에 눌러도 같은 지점이 두 번 생기지 않게 대표 행을 잡고 다시 본다
        tx.executeWithoutResult(s -> {
            jdbc.sql("select id from owners where id = :id for update").param("id", owner.id()).query().listOfRows();
            if (alreadyRegistered(rules)) {
                throw new FailedException(ALREADY_REGISTERED);
            }
            addCenter(owner.id(), rules, LocalDateTime.now(Dates.SEOUL).withNano(0));
        });
        return success(owners.profile(owner, null));
    }

    // 휴대폰: required, string, max:20, 정규식 (SignInController.addContactRules 와 같고 항목 이름만 대표자 휴대폰)
    private static void contact(Rules rules, Map<String, Object> body) {
        Object raw = body == null ? null : body.get("contact");
        if (raw != null && !(raw instanceof String)) {
            rules.addError("contact", "대표자 휴대폰", ":attribute(은)는 문자열이어야 합니다.");
            return;
        }
        rules.required("contact").string("contact", 20);
        if (rules.filled("contact") && !rules.get("contact").matches("(\\d-?){9,10}\\d")) {
            rules.addErrorAlso("contact", "대표자 휴대폰", ":attribute 형식이 올바르지 않습니다.");
        }
    }

    // required, date_format:Y-m-d, before_or_equal:today
    private static void openedOn(Rules rules, Map<String, Object> body) {
        Object raw = body == null ? null : body.get("opened_on");
        if (raw != null && !(raw instanceof String)) {
            rules.addError("opened_on", "개업일", ":attribute(은)는 Y-m-d 형식과 일치하지 않습니다.");
            return;
        }
        rules.required("opened_on").dateYmd("opened_on");
        if (rules.filled("opened_on") && !rules.hasError("opened_on")
                && java.time.LocalDate.parse(rules.get("opened_on")).isAfter(java.time.LocalDate.now(Dates.SEOUL))) {
            rules.addError("opened_on", "개업일", "개업일은 오늘까지의 날짜만 입력할 수 있습니다.");
        }
    }

    private void centerRules(Rules rules, Map<String, Object> body) {
        string(rules, body, "center_name", 50);
        businessNumber(rules, body);
        string(rules, body, "address", 255);
        rules.numericBetween("latitude", -90, 90, "-90", "90").numericBetween("longitude", -180, 180, "-180", "180");
    }

    // PHP Center::isAlreadyRegistered: 같은 사업자번호와 주소(띄어쓰기 무시). 사업자번호만 같은 것은 지점일 수 있어 막지 않는다
    private boolean alreadyRegistered(Rules rules) {
        // 탈퇴한 대표의 센터는 세지 않는다
        return jdbc.sql("select count(*) from centers c join owners o on o.id = c.owner_id and o.deleted_at is null where c.business_number = :b and replace(c.address, ' ', '') = :a and c.deleted_at is null")
                .param("b", rules.get("business_number")).param("a", rules.get("address").replace(" ", "")).query(Long.class).single() > 0;
    }

    private void addCenter(long ownerId, Rules rules, LocalDateTime now) {
        Double lat = rules.decimal("latitude");
        Double lng = rules.decimal("longitude");
        long centerId = 0;
        for (int attempt = 1; ; attempt++) {
            try {
                GeneratedKeyHolder keys = new GeneratedKeyHolder();
                jdbc.sql("insert into centers (owner_id, name, code, business_number, address, latitude, longitude, check_in_code, processing_agreement_required, created_at, updated_at) values (:o, :n, :code, :b, :a, :lat, :lng, :ci, 1, :now, :now)")
                        .param("o", ownerId).param("n", rules.get("center_name")).param("code", newCode()).param("b", rules.get("business_number"))
                        .param("a", rules.get("address")).param("lat", lat, java.sql.Types.DECIMAL).param("lng", lng, java.sql.Types.DECIMAL)
                        .param("ci", randomString(ALNUM, 32)).param("now", now).update(keys);
                centerId = keys.getKey().longValue();
                break;
            } catch (DuplicateKeyException e) {
                if (attempt >= 5 || !String.valueOf(e.getMessage()).contains("centers_code_unique")) {
                    throw e;
                }
            }
        }
        for (String type : List.of("OPERATION", "CONSULTATION")) {
            for (String[] h : HOURS) {
                jdbc.sql("insert into center_hours (center_id, type, day, start_time, end_time, is_closed, created_at, updated_at) values (:c, :t, :d, :s, :e, :x, :now, :now)")
                        .param("c", centerId).param("t", type).param("d", h[0]).param("s", h[1]).param("e", h[2]).param("x", Integer.parseInt(h[3])).param("now", now).update();
            }
        }
        jdbc.sql("insert into center_subscriptions (center_id, monthly_price, is_exempt, status, customer_key, created_at, updated_at) values (:c, :p, :x, 'PENDING', :k, :now, :now)")
                .param("c", centerId).param("p", billingEnabled ? defaultMonthlyPrice : null, java.sql.Types.INTEGER).param("x", billingEnabled ? 0 : 1)
                .param("k", UUID.randomUUID().toString()).param("now", now).update();
        jdbc.sql("update owners set center_id = :c, updated_at = :now where id = :id").param("c", centerId).param("now", now).param("id", ownerId).update();
    }

    private String newCode() {
        while (true) {
            String code = randomString(CODE_CHARACTERS, 5);
            if (jdbc.sql("select count(*) from centers where code = :c or trainer_invite_code = :c").param("c", code).query(Long.class).single() == 0) {
                return code;
            }
        }
    }

    private String randomString(String chars, int length) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < length; i++) {
            sb.append(chars.charAt(random.nextInt(chars.length())));
        }
        return sb.toString();
    }

    // JoinsByContact::getJoinBlockedMessage
    private String joinBlockedMessage(String contact) {
        if (jdbc.sql("select count(*) from owners where contact = :c and deleted_at is null").param("c", contact).query(Long.class).single() > 0) {
            return "이미 가입된 휴대폰 번호입니다.";
        }
        if (jdbc.sql("select count(*) from owners where contact = :c and deleted_at > :since").param("c", contact)
                .param("since", LocalDateTime.now(Dates.SEOUL).minusDays(7)).query(Long.class).single() > 0) {
            return "탈퇴 후 7일 이내에는 재가입이 불가합니다.";
        }
        return null;
    }

    private static Rules rules(Map<String, Object> body, String... fields) {
        return SignInController.newRules(body, NAMES, fields);
    }

    // required, string, max:N. 글자가 아닌 값은 문자열 규칙 실패
    private static void string(Rules rules, Map<String, Object> body, String field, int max) {
        Object raw = body == null ? null : body.get(field);
        if (raw != null && !(raw instanceof String)) {
            rules.addError(field, NAMES.getOrDefault(field, field), ":attribute(은)는 문자열이어야 합니다.");
        } else {
            rules.required(field).string(field, max);
        }
    }

    // required, string, digits:10 (숫자 JSON 은 string 규칙만 실패하고 digits 는 통과한다)
    private static void businessNumber(Rules rules, Map<String, Object> body) {
        Object raw = body == null ? null : body.get("business_number");
        if (raw != null && !(raw instanceof String)) {
            rules.addError("business_number", "사업자 등록번호", ":attribute(은)는 문자열이어야 합니다.");
            if (!raw.toString().matches("\\d{10}")) {
                rules.addErrorAlso("business_number", "사업자 등록번호", ":attribute(은)는 10자리 숫자여야 합니다.");
            }
            return;
        }
        rules.required("business_number");
        if (rules.filled("business_number") && !rules.get("business_number").matches("\\d{10}")) {
            rules.addError("business_number", "사업자 등록번호", ":attribute(은)는 10자리 숫자여야 합니다.");
        }
    }

    // required, string, 비밀번호 규칙, confirmed. 앞뒤 공백도 그대로 본다
    private static void password(Rules rules, Map<String, Object> body) {
        Object raw = body == null ? null : body.get("password");
        rules.required("password");
        if (raw == null) {
            return;
        }
        String pw = raw.toString();
        if (!(raw instanceof String)) {
            rules.addErrorAlso("password", "비밀번호", ":attribute(은)는 문자열이어야 합니다.");
        }
        if (!(raw instanceof String || raw instanceof Number) || !PasswordRule.matches(pw)) {
            rules.addErrorAlso("password", "비밀번호", ":attribute 형식이 올바르지 않습니다.");
        }
        Object confirm = body.get("password_confirmation");
        if (confirm == null || !pw.equals(confirm.toString())) {
            rules.addErrorAlso("password", "비밀번호", ":attribute 확인이 일치하지 않습니다.");
        }
    }

    private static final java.util.Set<String> ACCEPTED = java.util.Set.of("yes", "on", "1", "true");

    private static void accepted(Rules rules, Map<String, Object> body, String key, String label) {
        Object v = body != null && body.get("agrees") instanceof Map<?, ?> m ? m.get(key) : null;
        String text = v == null ? null : v instanceof Boolean b ? (b ? "1" : "0") : v.toString();
        if (text == null || !ACCEPTED.contains(text)) {
            rules.addError("agrees." + key, label, ":attribute에 동의해야 합니다.");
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
