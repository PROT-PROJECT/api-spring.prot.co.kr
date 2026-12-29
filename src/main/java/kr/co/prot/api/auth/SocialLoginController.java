package kr.co.prot.api.auth;

import kr.co.prot.api.common.ConsentVersions;
import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.Rules;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * 회원 소셜 로그인 (Spring 전용, PHP 에 없다). 카카오(access_token), Apple(identity_token).
 * 계정은 공급자가 준 id 로만 찾는다 (user_social_accounts). 이메일 일치로 자동 연결하지 않는다.
 * 공급자가 인증한 번호(카카오)가 있을 때만 기존 회원 번호와 같으면 연결하고, 번호를 못 받으면 contact=null 계정을 만든다 (번호는 /api/users/me/contact 로 인증해 채운다).
 * 정지·탈퇴 계정은 번호 로그인과 같은 문구로 거절하거나 같은 모양으로 알려 준다.
 */
@RestController
public class SocialLoginController {

    static final String DEVICE_AUD = "social_device";
    private static final String SUSPENDED = "이용이 정지된 계정입니다.";
    private static final java.util.Set<String> ACCEPTED = java.util.Set.of("yes", "on", "1", "true");
    private static final DateTimeFormatter FULL = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final SignInController auth;
    private final KakaoClient kakao;
    private final AppleVerifier apple;
    private final SignupTicket tickets;
    private final SocialTokenCrypto crypto;

    public SocialLoginController(JdbcClient jdbc, TransactionTemplate tx, SignInController auth, KakaoClient kakao, AppleVerifier apple, SignupTicket tickets, SocialTokenCrypto crypto) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.auth = auth;
        this.kakao = kakao;
        this.apple = apple;
        this.tickets = tickets;
        this.crypto = crypto;
    }

    @PostMapping("/api/social/kakao")
    Map<String, Object> kakaoLogin(@RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        return login(body, "KAKAO", () -> kakao.identify(str(body, "code"), str(body, "redirect_uri")), request);
    }

    @PostMapping("/api/social/apple")
    Map<String, Object> appleLogin(@RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        return login(body, "APPLE", () -> apple.identify(str(body, "code"), str(body, "redirect_uri"), optional(body, "nonce"), optional(body, "name")), request);
    }

    /** 로그인한 회원 계정에 카카오 계정을 잇는다 */
    @PostMapping("/api/social/kakao/link")
    Map<String, Object> kakaoLink(@RequestBody(required = false) Map<String, Object> body) {
        return link(identity(body, "KAKAO", () -> kakao.identify(str(body, "code"), str(body, "redirect_uri"))), "카카오");
    }

    /** 로그인한 회원 계정에 Apple 계정을 잇는다 */
    @PostMapping("/api/social/apple/link")
    Map<String, Object> appleLink(@RequestBody(required = false) Map<String, Object> body) {
        return link(identity(body, "APPLE", () -> apple.identify(str(body, "code"), str(body, "redirect_uri"), optional(body, "nonce"), null)), "Apple");
    }

    /**
     * 공급자가 확인한 사람. 약관 동의를 거쳐 다시 온 요청이나 새 기기에서 잇는 요청은 코드 없이 로그인 응답(agree_required)의 signup_ticket 으로 보낸다 (코드는 한 번만 쓸 수 있다).
     * 티켓이 있으면 코드는 보지 않고, 티켓의 공급자가 경로와 다르거나 만료, 변조, 다른 용도의 티켓이면 403
     */
    private SocialIdentity identity(Map<String, Object> body, String provider, java.util.function.Supplier<SocialIdentity> identify) {
        Object t = body == null ? null : body.get("signup_ticket");
        return t == null ? identify.get() : tickets.read(t instanceof String s ? s : "", provider, crypto);
    }

    private Map<String, Object> link(SocialIdentity who, String label) {
        long userId = CurrentAccount.get().orElseThrow().id();
        try {
            tx.executeWithoutResult(st -> {
                jdbc.sql("select id from users where id = :id for update").param("id", userId).query().listOfRows();
                List<Map<String, Object>> owner = jdbc.sql("select user_id from user_social_accounts where provider = :p and provider_user_id = :i")
                        .param("p", who.provider()).param("i", who.id()).query().listOfRows();
                if (!owner.isEmpty()) {
                    if (((Number) owner.get(0).get("user_id")).longValue() != userId) {
                        throw new FailedException("이미 다른 계정에 연결된 " + label + " 계정입니다.");
                    }
                    storeToken(who);
                    return;
                }
                if (jdbc.sql("select count(*) from user_social_accounts where user_id = :u and provider = :p").param("u", userId).param("p", who.provider()).query(Long.class).single() > 0) {
                    throw new FailedException("이미 다른 " + label + " 계정이 연결된 계정입니다.");
                }
                insertLink(userId, who);
            });
        } catch (DuplicateKeyException e) {
            throw new FailedException("이미 다른 계정에 연결된 " + label + " 계정입니다.");
        }
        return SignInController.success(SignInController.map("linked", true));
    }

    /** 탈퇴한 계정을 소셜 로그인 응답의 restore_ticket 으로 되살린다 (기존 번호 복구와 같은 처리) */
    @PostMapping("/api/social/restore")
    Map<String, Object> restore(@RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        com.nimbusds.jwt.JWTClaimsSet c = tickets.readFor(str(body, "restore_ticket"), "social_restore");
        long userId;
        String provider;
        String puid;
        try {
            userId = c.getLongClaim("user_id");
            provider = c.getStringClaim("provider");
            puid = c.getStringClaim("puid");
        } catch (java.text.ParseException | NullPointerException e) {
            throw new FailedException(SignupTicket.INVALID);
        }
        Boolean ok = tx.execute(st -> {
            List<Map<String, Object>> rows = jdbc.sql("select * from users where id = :id for update").param("id", userId).query().listOfRows();
            if (rows.isEmpty() || rows.get(0).get("deleted_at") == null) {
                return false;
            }
            Map<String, Object> u = rows.get(0);
            if (u.get("suspended_at") != null || (u.get("contact") != null && auth.isContactSuspended(AccountType.USER, (String) u.get("contact")))) {
                throw new FailedException(SUSPENDED);
            }
            if (LocalDateTime.parse(SignInController.ts(u.get("deleted_at")).replace(' ', 'T')).plusDays(7).isBefore(LocalDateTime.now(Dates.SEOUL))) {
                return false;
            }
            LocalDateTime now = LocalDateTime.now(Dates.SEOUL);
            jdbc.sql("update users set withdraw_reason = null, deleted_at = null, updated_at = :now where id = :id").param("now", now).param("id", userId).update();
            // 번호로 찾은 탈퇴 계정이면 이 소셜 계정을 이어 둔다 (그 사용자에게 이 공급자가 이미 있으면 그대로)
            if (jdbc.sql("select count(*) from user_social_accounts where user_id = :u and provider = :p").param("u", userId).param("p", provider).query(Long.class).single() == 0) {
                insertLink(userId, new SocialIdentity(provider, puid, null, null));
            }
            return true;
        });
        if (!Boolean.TRUE.equals(ok)) {
            throw new FailedException(SignupTicket.INVALID);
        }
        Map<String, Object> u = jdbc.sql("select * from users where id = :id").param("id", userId).query().listOfRows().get(0);
        return signedIn(u, false, request);
    }

    /** 필수 문자열 항목 (없거나 문자열이 아니면 422) */
    static String str(Map<String, Object> body, String field) {
        return str(body, field, field.equals("code") ? "인가 코드" : "리다이렉트 주소");
    }

    static String str(Map<String, Object> body, String field, String label) {
        Rules r = SignInController.newRules(body, Map.of(field, label), field);
        r.required(field);
        if (body != null && body.get(field) != null && !(body.get(field) instanceof String)) {
            r.addError(field, label, ":attribute(은)는 문자열이어야 합니다.");
        }
        r.string(field, 2048);
        r.validate();
        return r.get(field);
    }

    static String optional(Map<String, Object> body, String field) {
        return body != null && body.get(field) instanceof String s && !s.isBlank() ? (s.length() > 512 ? s.substring(0, 512) : s) : null;
    }

    private Map<String, Object> login(Map<String, Object> body, String provider, java.util.function.Supplier<SocialIdentity> identify, HttpServletRequest request) {
        // 약관 동의를 거쳐 다시 온 요청은 코드 없이 티켓으로 (코드는 한 번만 쓸 수 있다). 티켓이 있으면 코드는 보지 않는다
        SocialIdentity who = identity(body, provider, identify);
        for (int attempt = 0; ; attempt++) {
            try {
                // lock-order-ok: 첫 문장이 소셜 연결 행 잠금이고, 번호 주인 행은 읽기 전에 잠근다. 그 앞의 일반 SELECT(탈퇴 계정 안내)는 이미 잠근 연결 행의 계정만 읽는다
                return tx.execute(st -> attemptLogin(who, body, request));
            } catch (DuplicateKeyException e) {
                if (attempt >= 1) {
                    throw e;
                }
                // 같은 사람이 동시에 두 번 가입을 시작했다: 먼저 끝난 쪽의 계정으로 다시 로그인한다
            }
        }
    }

    private Map<String, Object> attemptLogin(SocialIdentity who, Map<String, Object> body, HttpServletRequest request) {
        List<Map<String, Object>> linked = jdbc.sql("select u.* from user_social_accounts s join users u on u.id = s.user_id where s.provider = :p and s.provider_user_id = :i for update")
                .param("p", who.provider()).param("i", who.id()).query().listOfRows();
        if (!linked.isEmpty()) {
            Map<String, Object> u = linked.get(0);
            storeToken(who);
            if (u.get("deleted_at") == null) {
                return signedIn(u, false, request);
            }
            Map<String, Object> w = withdrawn(u, who);
            if (w != null) {
                return w;
            }
            // 탈퇴 7일이 지난 계정의 연결은 끊고 새로 가입시킨다
            jdbc.sql("delete from user_social_accounts where provider = :p and provider_user_id = :i").param("p", who.provider()).param("i", who.id()).update();
        }
        String phone = who.phone();
        if (phone != null) {
            // 번호 주인 행을 먼저 잠근 뒤 읽는다 (일반 SELECT 가 먼저 있으면 스냅샷이 잠금을 기다리기 전에 잡힌다). 정지 번호 거절이 먼저인 우선순위는 그대로
            List<Map<String, Object>> same = jdbc.sql("select * from users where contact = :c and deleted_at is null order by id limit 1 for update").param("c", phone).query().listOfRows();
            if (jdbc.sql("select count(*) from users where contact = :c and suspended_at is not null").param("c", phone).query(Long.class).single() > 0) {
                throw new FailedException(SUSPENDED);
            }
            if (!same.isEmpty()) {
                Map<String, Object> u = same.get(0);
                long uid = ((Number) u.get("id")).longValue();
                if (jdbc.sql("select count(*) from user_social_accounts where user_id = :u and provider = :p").param("u", uid).param("p", who.provider()).query(Long.class).single() > 0) {
                    throw new FailedException("이미 다른 카카오 계정이 연결된 계정입니다.");
                }
                insertLink(uid, who);
                return signedIn(u, false, request);
            }
            List<Map<String, Object>> gone = jdbc.sql("select * from users where contact = :c and deleted_at > :since order by deleted_at desc limit 1")
                    .param("c", phone).param("since", LocalDateTime.now(Dates.SEOUL).minusDays(7)).query().listOfRows();
            if (!gone.isEmpty()) {
                return withdrawn(gone.get(0), who);
            }
        }
        // 같은 기기에서 로그아웃 전에 받아 둔 device_ticket 이 유효하면 그 회원에 붙인다. 동의를 마친 새 가입(signup_ticket)은 이미 처음부터 새 계정이라 보지 않는다
        if (body != null && body.get("signup_ticket") == null && body.get("device_ticket") instanceof String dt) {
            Map<String, Object> device = attachByDevice(dt, who);
            if (device != null) {
                return signedIn(device, false, request, "linked_by_device", true);
            }
        }
        // 새 계정은 약관 동의가 필수: agrees 가 없으면 만들지 않고 동의 화면을 거쳐 다시 보내게 한다. 있는데 하나라도 아니면 422
        Object agrees = body == null ? null : body.get("agrees");
        if (!(agrees instanceof Map<?, ?> a) || a.isEmpty()) {
            return SignInController.success(SignInController.map("result", "agree_required", "signup_ticket", tickets.issue(who, crypto.encrypt(who.refreshToken()))));
        }
        Rules r = SignInController.newRules(null, Map.of());
        for (Map.Entry<String, String> e : Map.of("age", "만 14세 이상", "terms", "서비스 이용약관", "privacy", "개인정보 처리방침").entrySet()) {
            Object v = a.get(e.getKey());
            if (v == null || !ACCEPTED.contains(String.valueOf(v).toLowerCase())) {
                r.addError("agrees." + e.getKey(), e.getValue(), ":attribute에 동의해야 합니다.");
            }
        }
        // 마케팅(선택): 번호 가입과 같은 검사 (1, 0, true, false 만)
        Object mk = a.get("marketing");
        if (mk != null && !List.of("1", "0", "true", "false").contains(mk.toString())) {
            r.addError("agrees.marketing", "마케팅 정보 수신", ":attribute(은)는 참 또는 거짓이어야 합니다.");
        }
        boolean marketing = mk != null && ACCEPTED.contains(mk.toString().toLowerCase());
        r.validate();
        long id = createUser(who, request, marketing);
        insertLink(id, who);
        return signedIn(jdbc.sql("select * from users where id = :id").param("id", id).query().listOfRows().get(0), true, request);
    }

    private Map<String, Object> signedIn(Map<String, Object> u, boolean isNew, HttpServletRequest request, Object... extra) {
        if (u.get("suspended_at") != null) {
            throw new FailedException(SUSPENDED);
        }
        List<Object> head = new java.util.ArrayList<>(List.of("result", "signed_in", "is_new", isNew, "needs_contact", u.get("contact") == null));
        head.addAll(List.of(extra));
        return auth.withToken(AccountType.USER, ((Number) u.get("id")).longValue(), request, head.toArray());
    }

    /**
     * device_ticket(로그인한 회원이 /api/social/device-ticket 으로 받아 둔 30일짜리 서명 값)이 가리키는 회원에 이 소셜 계정을 붙이고 그 회원 행을 돌려 준다.
     * 티켓이 만료, 변조, 다른 용도이거나 회원이 없음, 탈퇴, 정지이거나 그 회원에 같은 공급자가 이미 있으면 null (티켓을 무시하고 예전처럼 진행한다).
     * 회원 id 는 서명된 티켓에서만 읽고, 회원 행을 잠근 뒤 확인한다
     */
    private Map<String, Object> attachByDevice(String ticket, SocialIdentity who) {
        long userId;
        try {
            userId = tickets.readFor(ticket, DEVICE_AUD).getLongClaim("user_id");
        } catch (FailedException | java.text.ParseException | NullPointerException e) {
            return null;
        }
        List<Map<String, Object>> rows = jdbc.sql("select * from users where id = :id for update").param("id", userId).query().listOfRows();
        if (rows.isEmpty()) {
            return null;
        }
        Map<String, Object> u = rows.get(0);
        if (u.get("deleted_at") != null || u.get("suspended_at") != null || (u.get("contact") != null && auth.isContactSuspended(AccountType.USER, (String) u.get("contact")))
                || jdbc.sql("select count(*) from user_social_accounts where user_id = :u and provider = :p").param("u", userId).param("p", who.provider()).query(Long.class).single() > 0) {
            return null;
        }
        insertLink(userId, who);
        return u;
    }

    /** 탈퇴 7일 안이면 번호 로그인과 같은 모양(토큰 없음)으로 알려 준다. 지났으면 null */
    private Map<String, Object> withdrawn(Map<String, Object> u, SocialIdentity who) {
        if (u.get("suspended_at") != null) {
            throw new FailedException(SUSPENDED);
        }
        LocalDateTime deleted = LocalDateTime.parse(SignInController.ts(u.get("deleted_at")).replace(' ', 'T'));
        if (deleted.plusDays(7).isBefore(LocalDateTime.now(Dates.SEOUL))) {
            return null;
        }
        List<Map<String, Object>> center = u.get("center_id") == null ? List.of()
                : jdbc.sql("select name from centers where id = :id").param("id", u.get("center_id")).query().listOfRows();
        Map<String, Object> card = SignInController.map("name", u.get("name"), "nickname", u.get("nickname"), "created_at", SignInController.ts(u.get("created_at")),
                "center_name", center.isEmpty() ? null : center.get(0).get("name"));
        return SignInController.success(SignInController.map("result", "withdrawn", "deleted_at", FULL.format(deleted), "restorable_until", FULL.format(deleted.plusDays(7)), "withdrawn_user", card,
                "restore_ticket", tickets.issueFor("social_restore", 600_000, Map.of("user_id", ((Number) u.get("id")).longValue(), "provider", who.provider(), "puid", who.id()))));
    }

    private long createUser(SocialIdentity who, HttpServletRequest request, boolean marketing) {
        LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
        String name = who.name() == null ? "" : Rules.phpTrim(who.name().replaceAll("\\p{Cntrl}", ""));
        if (name.isEmpty() || name.codePointCount(0, name.length()) > 50) {
            name = "회원";   // 번호 가입의 이름 규칙(문자열, 50자 이하)에 어긋나면 기본값
        }
        GeneratedKeyHolder keys = new GeneratedKeyHolder();
        jdbc.sql("insert into users (name, contact, terms_agreed_at, marketing_agreed_at, created_at, updated_at) values (:n, :c, :t, :m, :now, :now)")
                .param("n", name).param("c", who.phone(), java.sql.Types.VARCHAR).param("t", now).param("m", marketing ? now : null, java.sql.Types.TIMESTAMP).param("now", now).update(keys);
        long id = keys.getKey().longValue();
        String platform = request.getHeader("X-Client-Platform");
        boolean known = platform != null && List.of("IOS", "ANDROID", "WEB").contains(platform);
        for (String doc : marketing ? List.of("USER_TERMS", "MARKETING") : List.of("USER_TERMS")) {
            jdbc.sql("insert into consent_records (account_type, account_id, document, version, center_id, platform, agreed_at, created_at, updated_at) values ('user', :id, :d, :v, null, :p, :now, :now, :now)")
                    .param("id", id).param("d", doc).param("v", ConsentVersions.of(doc)).param("p", known ? platform : null, java.sql.Types.VARCHAR).param("now", now).update();
        }
        return id;
    }

    /** 로그인할 때마다 Apple 이 준 새 refresh_token 으로 바꿔 둔다 (키가 없거나 토큰이 없으면 그대로) */
    private void storeToken(SocialIdentity who) {
        String enc = crypto.encrypt(who.refreshToken());
        if (enc != null) {
            jdbc.sql("update user_social_accounts set provider_refresh_token = :t where provider = :p and provider_user_id = :i").param("t", enc).param("p", who.provider()).param("i", who.id()).update();
        }
    }

    private void insertLink(long userId, SocialIdentity who) {
        LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
        jdbc.sql("insert into user_social_accounts (user_id, provider, provider_user_id, provider_refresh_token, created_at, updated_at) values (:u, :p, :i, :t, :now, :now)")
                .param("u", userId).param("p", who.provider()).param("i", who.id()).param("t", crypto.encrypt(who.refreshToken()), java.sql.Types.LONGVARCHAR).param("now", now).update();
    }
}
