package kr.co.prot.api.auth;

import kr.co.prot.api.common.ConsentVersions;
import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.Rules;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * 회원 소셜 로그인 (Spring 전용, PHP 에 없다). 카카오(access_token), Apple(identity_token).
 * 로그인은 공급자가 준 id 로 찾는다 (user_social_accounts). 처음 온 id 는 공급자가 인증한 번호(카카오)가 기존 회원 번호와 같거나, 확인한 이메일이 다른 방법으로 연결해 둔
 * 회원의 것과 같을 때 그 회원에 잇고 auto_linked 로 알린다. 후보가 둘 이상이거나 그 회원에 같은 공급자가 이미 연결돼 있으면 잇지 않는다. 번호를 못 받으면 contact=null 계정을 만든다 (번호는 /api/users/me/contact 로 인증해 채운다).
 * 정지·탈퇴 계정은 번호 로그인과 같은 문구로 거절하거나 같은 모양으로 알려 준다.
 */
@RestController
public class SocialLoginController {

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
    private final SocialRevoker revoker;
    private final kr.co.prot.api.scheduler.WithdrawnAccountEraser eraser;

    public SocialLoginController(JdbcClient jdbc, TransactionTemplate tx, SignInController auth, KakaoClient kakao, AppleVerifier apple, SignupTicket tickets, SocialTokenCrypto crypto, SocialRevoker revoker, kr.co.prot.api.scheduler.WithdrawnAccountEraser eraser) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.auth = auth;
        this.kakao = kakao;
        this.apple = apple;
        this.tickets = tickets;
        this.crypto = crypto;
        this.revoker = revoker;
        this.eraser = eraser;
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
                // 행을 잠근 뒤 다시 본다: 토큰을 받은 뒤 정지됐거나 (그 사이) 탈퇴했으면 잇지 않는다
                List<Map<String, Object>> me = jdbc.sql("select deleted_at, suspended_at, contact from users where id = :id for update").param("id", userId).query().listOfRows();
                if (me.isEmpty() || me.get(0).get("deleted_at") != null) {
                    throw new FailedException("로그인이 필요합니다.");
                }
                if (me.get(0).get("suspended_at") != null || (me.get(0).get("contact") != null && auth.isContactSuspended(AccountType.USER, (String) me.get(0).get("contact")))) {
                    throw new FailedException(SUSPENDED);
                }
                List<Map<String, Object>> owner = jdbc.sql("select user_id from user_social_accounts where provider = :p and provider_user_id = :i")
                        .param("p", who.provider()).param("i", who.id()).query().listOfRows();
                if (!owner.isEmpty()) {
                    if (((Number) owner.get(0).get("user_id")).longValue() != userId) {
                        throw new FailedException("이미 다른 계정에 연결된 " + label + " 계정입니다.");
                    }
                    remember(who);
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
            LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
            jdbc.sql("update users set withdraw_reason = null, deleted_at = null, restored_at = :now, updated_at = :now where id = :id").param("now", now).param("id", userId).update();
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
        return signedIn(u, false, false, request);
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
                // lock-order-ok: 첫 문장이 소셜 연결 행 잠금이고, 번호 주인 행과 이메일이 같은 행은 일반 SELECT 보다 먼저 잠근다. 그 앞의 일반 SELECT(탈퇴 계정 안내)는 이미 잠근 연결 행의 계정만 읽는다
                Map<String, Object> out = tx.execute(st -> attemptLogin(who, body, request));
                // 탈퇴한 계정에는 새 Apple 토큰을 남기지 않는다 (Apple 호출은 잠금을 놓은 뒤에)
                if (out.get("data") instanceof Map<?, ?> d && "withdrawn".equals(d.get("result"))) {
                    revoker.revokeAppleToken(AccountType.USER, who.id(), crypto.encrypt(who.refreshToken()));
                }
                return out;
            } catch (DuplicateKeyException | PessimisticLockingFailureException e) {
                if (attempt >= 1) {
                    throw e;
                }
                // 같은 사람이 동시에 두 번 가입을 시작했다 (중복 키 또는 교착): 먼저 끝난 쪽의 계정으로 다시 로그인한다
            }
        }
    }

    private Map<String, Object> attemptLogin(SocialIdentity who, Map<String, Object> body, HttpServletRequest request) {
        List<Map<String, Object>> linked = jdbc.sql("select u.* from user_social_accounts s join users u on u.id = s.user_id where s.provider = :p and s.provider_user_id = :i for update")
                .param("p", who.provider()).param("i", who.id()).query().listOfRows();
        if (!linked.isEmpty()) {
            Map<String, Object> u = linked.get(0);
            if (u.get("deleted_at") == null) {
                remember(who);
                return signedIn(u, false, false, request);
            }
            Map<String, Object> w = withdrawn(u, who);
            if (w != null) {
                // 복구해도 예전 주소가 남지 않게 이번에 확인한 이메일로 맞춘다 (탈퇴 계정에 새 토큰은 남기지 않는다)
                remember(new SocialIdentity(who.provider(), who.id(), who.phone(), who.name(), null, who.email()));
                return w;
            }
            // 신고를 확인 중인 계정의 연결은 개인정보 삭제처럼 남겨 둔다 (트레이너 쪽과 같다)
            if (eraser.hasPendingReport("user", ((Number) u.get("id")).longValue())) {
                throw new FailedException("지금은 이 계정으로 가입할 수 없습니다. 고객센터에 문의해 주세요.");
            }
            // 탈퇴 7일이 지난 계정의 연결은 끊고 새로 가입시킨다
            jdbc.sql("delete from user_social_accounts where provider = :p and provider_user_id = :i").param("p", who.provider()).param("i", who.id()).update();
        }
        String phone = who.phone();
        Map<String, Object> phoneOwner = null;
        if (phone != null) {
            // 번호 주인 행을 먼저 잠근 뒤 읽는다 (일반 SELECT 가 먼저 있으면 스냅샷이 잠금을 기다리기 전에 잡힌다). 정지 번호 거절이 먼저인 우선순위는 그대로
            List<Map<String, Object>> same = jdbc.sql("select * from users where contact = :c and deleted_at is null order by id limit 1 for update").param("c", phone).query().listOfRows();
            phoneOwner = same.isEmpty() ? null : same.get(0);
        }
        List<Map<String, Object>> mailed = sameEmail(who.email());
        if (phone != null && jdbc.sql("select count(*) from users where contact = :c and suspended_at is not null").param("c", phone).query(Long.class).single() > 0) {
            throw new FailedException(SUSPENDED);
        }
        // 이메일도 번호처럼 탈퇴한 계정의 정지까지 본다
        if (mailed.stream().anyMatch(u -> u.get("suspended_at") != null)) {
            throw new FailedException(SUSPENDED);
        }
        if (phone != null && phoneOwner == null) {
            List<Map<String, Object>> gone = jdbc.sql("select * from users where contact = :c and deleted_at > :since order by deleted_at desc limit 1")
                    .param("c", phone).param("since", LocalDateTime.now(Dates.SEOUL).minusDays(7)).query().listOfRows();
            if (!gone.isEmpty()) {
                return withdrawn(gone.get(0), who);
            }
        }
        // 같은 사람일 수 있는 회원 (번호 주인, 이메일이 같은 탈퇴하지 않은 회원). 둘 이상이면 고르지 않는다
        Map<Object, Map<String, Object>> candidates = new LinkedHashMap<>();
        if (phoneOwner != null) {
            candidates.put(phoneOwner.get("id"), phoneOwner);
        }
        mailed.stream().filter(u -> u.get("deleted_at") == null).forEach(u -> candidates.put(u.get("id"), u));
        // 해제한 회원도 후보로 센다 (먼저 빼면 둘이던 후보가 하나가 되어 다른 쪽에 이어진다). 남은 한 명이 이메일로만 찾은 해제한 회원이면 잇지 않는다
        if (candidates.size() == 1 && (phoneOwner != null || !hasUnlinked(candidates.keySet().iterator().next()))) {
            Map<String, Object> u = candidates.values().iterator().next();
            // 공급자가 준 번호가 그 회원의 번호와 다르면 이메일이 같아도 잇지 않는다
            boolean otherPhone = phone != null && u.get("contact") != null && !phone.equals(u.get("contact"));
            long uid = ((Number) u.get("id")).longValue();
            if (!otherPhone && jdbc.sql("select count(*) from user_social_accounts where user_id = :u and provider = :p").param("u", uid).param("p", who.provider()).query(Long.class).single() == 0) {
                if (u.get("contact") != null && auth.isContactSuspended(AccountType.USER, (String) u.get("contact"))) {
                    throw new FailedException(SUSPENDED);
                }
                insertLink(uid, who);
                return signedIn(u, false, true, request);
            }
            if (phoneOwner != null) {
                throw new FailedException("이미 다른 카카오 계정이 연결된 계정입니다.");
            }
        }
        // 새 계정은 약관 동의가 필수: agrees 가 없으면 만들지 않고 동의 화면을 거쳐 다시 보내게 한다. 있는데 하나라도 아니면 422
        Object agrees = body == null ? null : body.get("agrees");
        if (!(agrees instanceof Map<?, ?> a) || a.isEmpty()) {
            return SignInController.success(SignInController.map("result", "agree_required", "signup_ticket", tickets.issue(who, crypto)));
        }
        Rules r = SignInController.newRules(null, Map.of());
        for (Map.Entry<String, String> e : Map.of("age", "만 14세 이상", "terms", "서비스 이용약관", "privacy", "개인정보 처리방침").entrySet()) {
            Object v = a.get(e.getKey());
            if (v == null || !ACCEPTED.contains(String.valueOf(v).toLowerCase())) {
                r.addError("agrees." + e.getKey(), e.getValue(), ":attribute에 동의해야 합니다.");
            }
        }
        // 마케팅, 위치기반서비스(선택): 번호 가입과 같은 검사 (1, 0, true, false 만)
        for (Map.Entry<String, String> e : Map.of("marketing", "마케팅 정보 수신", "location", "위치기반서비스 이용약관").entrySet()) {
            Object v = a.get(e.getKey());
            if (v != null && !List.of("1", "0", "true", "false").contains(v.toString())) {
                r.addError("agrees." + e.getKey(), e.getValue(), ":attribute(은)는 참 또는 거짓이어야 합니다.");
            }
        }
        boolean marketing = ACCEPTED.contains(String.valueOf(a.get("marketing")).toLowerCase());
        boolean location = ACCEPTED.contains(String.valueOf(a.get("location")).toLowerCase());
        r.validate();
        // 번호와 이메일이 서로 다른 회원을 가리킨 경우: 같은 번호의 계정을 하나 더 만들지 않는다
        if (phoneOwner != null) {
            throw new FailedException("이미 가입된 휴대폰 번호입니다. 쓰던 방법으로 로그인한 뒤 연결해 주세요.");
        }
        long id = createUser(who, request, marketing, location);
        insertLink(id, who);
        return signedIn(jdbc.sql("select * from users where id = :id").param("id", id).query().listOfRows().get(0), true, false, request);
    }

    /** 이 이메일을 가진 연결의 회원 (탈퇴 포함). 행을 잠그고 읽어 잠금 뒤의 값을 본다 */
    private List<Map<String, Object>> sameEmail(String email) {
        if (usable(email) == null) {
            return List.of();
        }
        return jdbc.sql("select u.*, s.email as social_email from user_social_accounts s join users u on u.id = s.user_id where s.email = :e for update")
                .param("e", email).query().listOfRows().stream()
                // 컬럼 collation 은 악센트가 다른 글자도 같게 보므로 글자까지 같은 것만 남긴다
                .filter(u -> email.equals(u.get("social_email"))).toList();
    }

    /** 로그인 방법을 해제한 적이 있는 회원은 이메일로 잇지 않는다 (번호로 잇는 것과 정지 확인은 그대로) */
    private boolean hasUnlinked(Object userId) {
        return jdbc.sql("select count(*) from user_social_unlinks where user_id = :u").param("u", userId).query(Long.class).single() > 0;
    }

    private Map<String, Object> signedIn(Map<String, Object> u, boolean isNew, boolean autoLinked, HttpServletRequest request) {
        if (u.get("suspended_at") != null) {
            throw new FailedException(SUSPENDED);
        }
        return auth.withToken(AccountType.USER, ((Number) u.get("id")).longValue(), request,
                "result", "signed_in", "is_new", isNew, "needs_contact", u.get("contact") == null, "auto_linked", autoLinked);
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

    private long createUser(SocialIdentity who, HttpServletRequest request, boolean marketing, boolean location) {
        LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
        String name = who.name() == null ? "" : Rules.phpTrim(who.name().replaceAll("\\p{Cntrl}", ""));
        if (name.isEmpty() || name.codePointCount(0, name.length()) > 50) {
            name = "회원";   // 번호 가입의 이름 규칙(문자열, 50자 이하)에 어긋나면 기본값
        }
        GeneratedKeyHolder keys = new GeneratedKeyHolder();
        jdbc.sql("insert into users (name, contact, terms_agreed_at, marketing_agreed_at, location_agreed_at, created_at, updated_at) values (:n, :c, :t, :m, :l, :now, :now)")
                .param("n", name).param("c", who.phone(), java.sql.Types.VARCHAR).param("t", now).param("m", marketing ? now : null, java.sql.Types.TIMESTAMP)
                .param("l", location ? now : null, java.sql.Types.TIMESTAMP).param("now", now).update(keys);
        long id = keys.getKey().longValue();
        String platform = request.getHeader("X-Client-Platform");
        boolean known = platform != null && List.of("IOS", "ANDROID", "WEB").contains(platform);
        List<String> docs = new ArrayList<>(List.of("USER_TERMS"));
        if (marketing) {
            docs.add("MARKETING");
        }
        if (location) {
            docs.add("LOCATION_TERMS");
        }
        for (String doc : docs) {
            jdbc.sql("insert into consent_records (account_type, account_id, document, version, center_id, platform, agreed_at, created_at, updated_at) values ('user', :id, :d, :v, null, :p, :now, :now, :now)")
                    .param("id", id).param("d", doc).param("v", ConsentVersions.of(doc)).param("p", known ? platform : null, java.sql.Types.VARCHAR).param("now", now).update();
        }
        return id;
    }

    /**
     * 이미 연결된 계정의 로그인: Apple 이 준 새 refresh_token(키나 토큰이 없으면 그대로)과 확인된 이메일을 바꿔 둔다.
     * 카카오는 이번에 받은 값 그대로 두어 못 받으면 비운다 (만료됐거나 동의를 거둔 주소로 이어지지 않게). Apple 은 받은 경우에만 바꾸고, 받았지만 쓸 수 없으면 비운다.
     * 연결을 해제한 회원의 빈 글자 표시는 그대로 둔다
     */
    private void remember(SocialIdentity who) {
        jdbc.sql("update user_social_accounts set provider_refresh_token = coalesce(:t, provider_refresh_token), email = if(email = '', email, if(:keep, email, :e)) where provider = :p and provider_user_id = :i")
                .param("t", crypto.encrypt(who.refreshToken()), java.sql.Types.LONGVARCHAR).param("keep", "APPLE".equals(who.provider()) && who.email() == null)
                .param("e", usable(who.email()), java.sql.Types.VARCHAR).param("p", who.provider()).param("i", who.id()).update();
    }

    private static String usable(String email) {
        return email == null || email.isEmpty() ? null : email;
    }

    private void insertLink(long userId, SocialIdentity who) {
        LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
        jdbc.sql("insert into user_social_accounts (user_id, provider, provider_user_id, provider_refresh_token, email, created_at, updated_at) values (:u, :p, :i, :t, :e, :now, :now)")
                .param("u", userId).param("p", who.provider()).param("i", who.id()).param("t", crypto.encrypt(who.refreshToken()), java.sql.Types.LONGVARCHAR)
                .param("e", usable(who.email()), java.sql.Types.VARCHAR).param("now", now).update();
    }
}
