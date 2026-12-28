package kr.co.prot.api.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.crypto.ECDSAVerifier;
import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.gen.ECKeyGenerator;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.json.JsonMapper;

/** 소셜 로그인과 번호 저장 (가짜 카카오, 가짜 Apple 키 서버를 같은 프로세스에 띄운다). 스키마는 contract/ci/schema.sql 을 넣은 MySQL */
@SpringBootTest
@AutoConfigureMockMvc
class SocialLoginTest {

    static final String APP_ID = "424242";
    static final String AUD = "kr.co.prot.test";
    static final String CB = "https://app.test/cb";
    static final String APPLE_CB = "https://app.test/apple";
    static HttpServer kakao;
    static HttpServer keys;
    static RSAKey signing;
    static RSAKey other;
    static ECKey appleSecretKey;
    static String applePem;
    static final AtomicInteger ip = new AtomicInteger(1);
    static final Set<String> usedCodes = ConcurrentHashMap.newKeySet();
    static final Map<String, String> appleCodes = new ConcurrentHashMap<>();   // 코드 -> 그 코드로 돌려줄 id_token
    static final List<String> appleSecretErrors = new CopyOnWriteArrayList<>();

    static byte[] readAll(com.sun.net.httpserver.HttpExchange ex) throws java.io.IOException {
        return ex.getRequestBody().readAllBytes();
    }

    static Map<String, String> form(String body) {
        Map<String, String> m = new java.util.HashMap<>();
        for (String kv : body.split("&")) {
            String[] p = kv.split("=", 2);
            m.put(java.net.URLDecoder.decode(p[0], StandardCharsets.UTF_8), p.length > 1 ? java.net.URLDecoder.decode(p[1], StandardCharsets.UTF_8) : "");
        }
        return m;
    }

    static void reply(com.sun.net.httpserver.HttpExchange ex, int code, String body) throws java.io.IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(code, b.length);
        ex.getResponseBody().write(b);
        ex.close();
    }

    static {
        try {
            signing = new RSAKeyGenerator(2048).keyID("k1").generate();
            other = new RSAKeyGenerator(2048).keyID("k1").generate();
            appleSecretKey = new ECKeyGenerator(Curve.P_256).keyID("KEY1").generate();
            applePem = "-----BEGIN PRIVATE KEY-----\\n" + java.util.Base64.getEncoder().encodeToString(appleSecretKey.toECPrivateKey().getEncoded()) + "\\n-----END PRIVATE KEY-----";
            kakao = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            kakao.createContext("/oauth/token", ex -> {
                Map<String, String> f = form(new String(readAll(ex), StandardCharsets.UTF_8));
                String code = f.getOrDefault("code", "");
                if (!"authorization_code".equals(f.get("grant_type")) || !"restkey".equals(f.get("client_id")) || !"ksecret".equals(f.get("client_secret")) || !CB.equals(f.get("redirect_uri"))
                        || !code.startsWith("c-") || !usedCodes.add(code)) {
                    reply(ex, 400, "{\"error\":\"invalid_grant\"}");
                } else if (code.equals("c-error")) {
                    reply(ex, 500, "{}");
                } else {
                    reply(ex, 200, "{\"access_token\":\"" + code.substring(2).split("~")[0] + "\"}");
                }
            });
            kakao.createContext("/v1", ex -> {
                String t = ex.getRequestHeaders().getFirst("Authorization").replace("Bearer ", "");
                reply(ex, 200, "{\"id\":" + idOf(t) + ",\"app_id\":" + (t.equals("t-otherapp") ? "999" : APP_ID) + "}");
            });
            kakao.createContext("/v2", ex -> {
                String t = ex.getRequestHeaders().getFirst("Authorization").replace("Bearer ", "");
                String acc = t.startsWith("t-phone") ? "{\"has_phone_number\":true,\"phone_number_needs_agreement\":false,\"phone_number\":\"+82 10-" + (t.equals("t-phone-existing") ? "7777-0001" : "7777-0002") + "\",\"profile\":{\"nickname\":\"카카오닉\"}}"
                        : "{\"has_phone_number\":false,\"profile\":{\"nickname\":\"번호없음\"}}";
                reply(ex, 200, "{\"id\":" + idOf(t) + ",\"kakao_account\":" + acc + "}");
            });
            kakao.start();
            keys = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            keys.createContext("/keys", ex -> reply(ex, 200, new JWKSet(signing.toPublicJWK()).toString()));
            keys.createContext("/auth/token", ex -> {
                Map<String, String> f = form(new String(readAll(ex), StandardCharsets.UTF_8));
                try {
                    // client_secret 이 우리가 약속한 ES256 JWT 인지 (서명, kid, iss=팀, sub=클라이언트, aud, 5분 안에 만료)
                    SignedJWT sj = SignedJWT.parse(f.getOrDefault("client_secret", ""));
                    JWTClaimsSet c = sj.getJWTClaimsSet();
                    if (!sj.verify(new ECDSAVerifier(appleSecretKey.toECPublicKey())) || !"KEY1".equals(sj.getHeader().getKeyID()) || !JWSAlgorithm.ES256.equals(sj.getHeader().getAlgorithm())
                            || !"TEAM1".equals(c.getIssuer()) || !AUD.equals(c.getSubject()) || !c.getAudience().contains("https://appleid.apple.com")
                            || c.getExpirationTime().getTime() > System.currentTimeMillis() + 360_000 || c.getExpirationTime().getTime() < System.currentTimeMillis()) {
                        appleSecretErrors.add("client_secret 내용이 다름");
                        reply(ex, 400, "{\"error\":\"invalid_client\"}");
                        return;
                    }
                } catch (Exception e) {
                    appleSecretErrors.add("client_secret 읽기 실패");
                    reply(ex, 400, "{\"error\":\"invalid_client\"}");
                    return;
                }
                String idToken = appleCodes.remove(f.getOrDefault("code", ""));
                if (idToken == null || !AUD.equals(f.get("client_id")) || !APPLE_CB.equals(f.get("redirect_uri")) || !"authorization_code".equals(f.get("grant_type"))) {
                    reply(ex, 400, "{\"error\":\"invalid_grant\"}");
                } else {
                    reply(ex, 200, "{\"id_token\":\"" + idToken + "\",\"access_token\":\"x\"}");
                }
            });
            keys.start();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static long idOf(String t) {
        return 9_000_000_000L + Math.abs(t.hashCode() % 100000);
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        String base = "http://127.0.0.1:" + kakao.getAddress().getPort();
        r.add("prot.kakao.api-base", () -> base);
        r.add("prot.kakao.auth-base", () -> base);
        r.add("prot.kakao.app-id", () -> APP_ID);
        r.add("prot.kakao.rest-api-key", () -> "restkey");
        r.add("prot.kakao.client-secret", () -> "ksecret");
        r.add("prot.kakao.redirect-uris", () -> CB + ",https://app.test/cb2");
        String ak = "http://127.0.0.1:" + keys.getAddress().getPort();
        r.add("prot.apple.keys-url", () -> ak + "/keys");
        r.add("prot.apple.auth-base", () -> ak);
        r.add("prot.apple.client-id", () -> AUD);
        r.add("prot.apple.team-id", () -> "TEAM1");
        r.add("prot.apple.key-id", () -> "KEY1");
        r.add("prot.apple.private-key", () -> applePem);
        r.add("prot.apple.redirect-uris", () -> APPLE_CB);
    }

    @AfterAll
    static void stop() {
        kakao.stop(0);
        keys.stop(0);
    }

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @Autowired JwtIssuer jwt;
    final JsonMapper json = JsonMapper.builder().build();

    @AfterEach
    void clean() {
        jdbc.sql("delete from user_social_accounts where provider_user_id like '9000%' or provider_user_id like 'apple-%'").update();
        jdbc.sql("delete from contact_verifications where contact like '0107777%'").update();
        jdbc.sql("delete from consent_records where account_type = 'user' and account_id in (select id from users where name in ('카카오닉','번호없음','테스트소셜'))").update();
        jdbc.sql("delete from users where name in ('카카오닉','번호없음','테스트소셜') or contact like '0107777%'").update();
    }

    @SuppressWarnings("unchecked")
    Map<String, Object> call(String path, String body, String token, int expected) throws Exception {
        var req = post(path).contentType("application/json").content(body).header("X-Real-IP", "10.9.9." + ip.getAndIncrement());
        if (token != null) {
            req.header("Authorization", "Bearer " + token);
        }
        MvcResult r = mvc.perform(req).andExpect(status().is(expected)).andReturn();
        String s = r.getResponse().getContentAsString(StandardCharsets.UTF_8);
        return s.isEmpty() ? Map.of() : (Map<String, Object>) json.readValue(s, Object.class);
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> data(Map<String, Object> m) {
        return (Map<String, Object>) m.get("data");
    }

    long userCount(String where) {
        return jdbc.sql("select count(*) from users where " + where).query(Long.class).single();
    }

    long newUser(String name, String contact, boolean suspended) {
        jdbc.sql("insert into users (name, contact, suspended_at, created_at, updated_at) values (:n, :c, :s, now(), now())")
                .param("n", name).param("c", contact, java.sql.Types.VARCHAR).param("s", suspended ? LocalDateTime.now() : null, java.sql.Types.TIMESTAMP).update();
        return jdbc.sql("select max(id) from users").query(Long.class).single();
    }

    String appleToken(RSAKey key, String aud, String iss, long expMs, String nonce, String sub) throws Exception {
        JWTClaimsSet.Builder c = new JWTClaimsSet.Builder().issuer(iss).audience(aud).subject(sub).expirationTime(new Date(expMs));
        if (nonce != null) {
            c.claim("nonce", nonce);
        }
        SignedJWT j = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.getKeyID()).build(), c.build());
        j.sign(new RSASSASigner(key));
        return j.serialize();
    }

    static final String AG = ",\"agrees\":{\"age\":true,\"terms\":true,\"privacy\":true}";

    static String kakaoBody(String token, String extra) {
        return "{\"code\":\"c-" + token + "~" + System.nanoTime() + "\",\"redirect_uri\":\"" + CB + "\"" + extra + "}";
    }

    @Value("${prot.jwt.secret}") String secret;

    String appleLogin(String sub, String nonce, String extra) throws Exception {
        String code = "ac-" + sub + "-" + System.nanoTime();
        appleCodes.put(code, appleToken(signing, AUD, "https://appleid.apple.com", System.currentTimeMillis() + 600_000, nonce, sub));
        return "{\"code\":\"" + code + "\",\"redirect_uri\":\"" + APPLE_CB + "\"" + extra + "}";
    }

    @Test
    void kakaoNoPhoneCreatesNumberlessAccountThenLogsIn() throws Exception {
        Map<String, Object> first = data(call("/api/social/kakao", kakaoBody("t-nophone", AG), null, 200));
        assertEquals(true, first.get("is_new"));
        assertEquals(true, first.get("needs_contact"));
        assertNotNull(first.get("token"));
        assertEquals(1, userCount("name = '번호없음' and contact is null"));
        Map<String, Object> second = data(call("/api/social/kakao", kakaoBody("t-nophone", ""), null, 200));
        assertEquals(false, second.get("is_new"));
        assertEquals(1, userCount("name = '번호없음'"));
    }

    @Test
    void kakaoPhoneCreatesAccountWithVerifiedNumber() throws Exception {
        Map<String, Object> d = data(call("/api/social/kakao", kakaoBody("t-phone-new", AG), null, 200));
        assertEquals(true, d.get("is_new"));
        assertEquals(false, d.get("needs_contact"));
        assertEquals(1, userCount("contact = '01077770002'"));
    }

    @Test
    void kakaoPhoneLinksToExistingMemberWithSameNumberWithoutAgreements() throws Exception {
        long id = newUser("테스트소셜", "01077770001", false);
        Map<String, Object> d = data(call("/api/social/kakao", kakaoBody("t-phone-existing", ""), null, 200));
        assertEquals(false, d.get("is_new"));
        assertEquals(1, userCount("contact = '01077770001'"));
        assertEquals(id, jdbc.sql("select user_id from user_social_accounts where provider = 'KAKAO'").query(Long.class).single());
    }

    @Test
    void kakaoRejectsBadCodesAndSettings() throws Exception {
        call("/api/social/kakao", "{\"code\":\"c-t-otherapp\",\"redirect_uri\":\"" + CB + "\"}", null, 403);   // 다른 앱의 토큰
        call("/api/social/kakao", "{\"code\":\"bogus\",\"redirect_uri\":\"" + CB + "\"}", null, 403);   // 카카오가 거절한 코드
        call("/api/social/kakao", "{\"code\":\"c-t-nophone\",\"redirect_uri\":\"https://evil.test/cb\"}", null, 403);   // 허용 목록에 없음
        call("/api/social/kakao", "{\"code\":\"c-t-nophone\",\"redirect_uri\":\"https://app.test/cb2\"}", null, 403);   // 목록에는 있지만 카카오 쪽 redirect 불일치
        call("/api/social/kakao", "{\"code\":\"c-error\",\"redirect_uri\":\"" + CB + "\"}", null, 503);
        call("/api/social/kakao", "{\"redirect_uri\":\"" + CB + "\"}", null, 422);
        call("/api/social/kakao", "{\"code\":[1],\"redirect_uri\":\"" + CB + "\"}", null, 422);
        call("/api/social/kakao", "{\"access_token\":\"t-nophone\"}", null, 422);   // 예전 입력은 받지 않는다
        assertEquals(0, userCount("name = '번호없음'"));
    }

    @Test
    void kakaoCodeCanBeUsedOnlyOnce() throws Exception {
        String once = kakaoBody("t-nophone-once", AG);
        call("/api/social/kakao", once, null, 200);
        call("/api/social/kakao", once, null, 403);
    }

    @Test
    void suspendedLinkedAccountIsRejected() throws Exception {
        call("/api/social/kakao", kakaoBody("t-nophone", AG), null, 200);
        jdbc.sql("update users set suspended_at = now() where name = '번호없음'").update();
        Map<String, Object> r = call("/api/social/kakao", kakaoBody("t-nophone", ""), null, 403);
        assertEquals("이용이 정지된 계정입니다.", r.get("message"));
    }

    @Test
    void newAccountGoesThroughSignupTicket() throws Exception {
        Map<String, Object> need = data(call("/api/social/kakao", kakaoBody("t-phone-ticket", ""), null, 200));
        assertEquals("agree_required", need.get("result"));
        assertNull(need.get("token"));
        String ticket = (String) need.get("signup_ticket");
        assertNotNull(ticket);
        assertEquals(0, userCount("contact = '01077770002'"));
        call("/api/social/kakao", "{\"signup_ticket\":\"" + ticket + "\",\"agrees\":{\"age\":true,\"terms\":true,\"privacy\":false}}", null, 422);
        assertEquals(0, userCount("contact = '01077770002'"));
        // 코드는 이미 썼지만 티켓으로 가입한다 (인증 번호는 티켓 안에 서명되어 있다)
        Map<String, Object> ok = data(call("/api/social/kakao", "{\"signup_ticket\":\"" + ticket + "\"" + AG + "}", null, 200));
        assertEquals(true, ok.get("is_new"));
        assertEquals(false, ok.get("needs_contact"));
        assertEquals(1, userCount("contact = '01077770002' and terms_agreed_at is not null"));
        assertEquals(1, jdbc.sql("select count(*) from consent_records where document = 'USER_TERMS' and account_type = 'user' and account_id = (select id from users where contact = '01077770002')").query(Long.class).single());
        // 다시 보내도 같은 계정으로 로그인만 된다
        Map<String, Object> again = data(call("/api/social/kakao", "{\"signup_ticket\":\"" + ticket + "\"" + AG + "}", null, 200));
        assertEquals(false, again.get("is_new"));
        assertEquals(1, userCount("contact = '01077770002'"));
    }

    String forged(String provider, long expMs, boolean sign, String aud) throws Exception {
        JWTClaimsSet c = new JWTClaimsSet.Builder().audience(aud).expirationTime(new Date(expMs)).claim("provider", provider).claim("puid", "9000999").build();
        SignedJWT j = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), c);
        j.sign(new com.nimbusds.jose.crypto.MACSigner(sign ? secret.getBytes(StandardCharsets.UTF_8) : "x".repeat(40).getBytes(StandardCharsets.UTF_8)));
        return j.serialize();
    }

    @Test
    void signupTicketRejectsTamperExpiryOtherProviderAndMixups() throws Exception {
        long future = System.currentTimeMillis() + 600_000;
        call("/api/social/kakao", "{\"signup_ticket\":\"" + forged("KAKAO", future, true, "social_signup") + "\"" + AG + "}", null, 200);   // 올바른 모양이면 통과 (시험 도구가 만든 정상 티켓)
        jdbc.sql("delete from user_social_accounts where provider_user_id = '9000999'").update();
        jdbc.sql("delete from users where name = '회원'").update();
        call("/api/social/kakao", "{\"signup_ticket\":\"" + forged("KAKAO", future, false, "social_signup") + "\"" + AG + "}", null, 403);   // 서명이 다름
        call("/api/social/kakao", "{\"signup_ticket\":\"" + forged("KAKAO", System.currentTimeMillis() - 1000, true, "social_signup") + "\"" + AG + "}", null, 403);   // 만료
        call("/api/social/apple", "{\"signup_ticket\":\"" + forged("KAKAO", future, true, "social_signup") + "\"" + AG + "}", null, 403);   // 다른 공급자
        call("/api/social/kakao", "{\"signup_ticket\":\"" + forged("KAKAO", future, true, "other") + "\"" + AG + "}", null, 403);   // 용도가 다름
        call("/api/social/kakao", "{\"signup_ticket\":\"not.a.jwt\"" + AG + "}", null, 403);
        String login = jwt.issue(AccountType.USER, 1, "http://x/");
        call("/api/social/kakao", "{\"signup_ticket\":\"" + login + "\"" + AG + "}", null, 403);   // 로그인 토큰은 티켓이 아니다
        // 티켓은 로그인 토큰으로 쓸 수 없다
        String ticket = (String) data(call("/api/social/kakao", kakaoBody("t-nophone-x", ""), null, 200)).get("signup_ticket");
        var r = org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/users/me").header("Authorization", "Bearer " + ticket);
        mvc.perform(r).andExpect(status().isUnauthorized());
        assertEquals(0, jdbc.sql("select count(*) from user_social_accounts where provider_user_id = '9000999'").query(Long.class).single());
    }

    @Test
    void appleExchangesCodeAndVerifiesIdToken() throws Exception {
        Map<String, Object> ok = data(call("/api/social/apple", appleLogin("apple-001", "n1", ",\"nonce\":\"n1\",\"name\":\"테스트소셜\"" + AG), null, 200));
        assertEquals(true, ok.get("is_new"));
        assertEquals(true, ok.get("needs_contact"));
        assertEquals(1, userCount("name = '테스트소셜' and contact is null"));
        assertEquals(List.of(), appleSecretErrors);
        Map<String, Object> again = data(call("/api/social/apple", appleLogin("apple-001", null, ",\"name\":\"무시\""), null, 200));
        assertEquals(false, again.get("is_new"));   // 기존 계정이라 이름을 쓰지 않는다
        assertEquals(0, userCount("name = '무시'"));
        // 이름이 없으면 기본값
        data(call("/api/social/apple", appleLogin("apple-008", null, AG), null, 200));
        assertEquals(1, userCount("name = '회원' and id = (select user_id from user_social_accounts where provider_user_id = 'apple-008')"));
        jdbc.sql("delete from user_social_accounts where provider_user_id = 'apple-008'").update();
        jdbc.sql("delete from users where name = '회원'").update();
    }

    @Test
    void appleRejectsBadTokensCodesAndNonce() throws Exception {
        long future = System.currentTimeMillis() + 600_000;
        String iss = "https://appleid.apple.com";
        String[][] bad = {
                {"other-key", appleToken(other, AUD, iss, future, null, "apple-002")},
                {"aud", appleToken(signing, "kr.other", iss, future, null, "apple-003")},
                {"iss", appleToken(signing, AUD, "https://evil.example", future, null, "apple-004")},
                {"exp", appleToken(signing, AUD, iss, System.currentTimeMillis() - 600_000, null, "apple-005")},
                {"nonce", appleToken(signing, AUD, iss, future, "other", "apple-006")},
        };
        for (String[] b : bad) {
            String code = "ac-" + b[0] + System.nanoTime();
            appleCodes.put(code, b[1]);
            call("/api/social/apple", "{\"code\":\"" + code + "\",\"redirect_uri\":\"" + APPLE_CB + "\",\"nonce\":\"n1\"" + AG + "}", null, 403);
        }
        call("/api/social/apple", "{\"code\":\"unknown\",\"redirect_uri\":\"" + APPLE_CB + "\"}", null, 403);
        call("/api/social/apple", "{\"code\":\"x\",\"redirect_uri\":\"https://evil.test\"}", null, 403);
        call("/api/social/apple", "{\"identity_token\":\"x\"}", null, 422);
        String once = appleLogin("apple-009", null, AG);
        call("/api/social/apple", once, null, 200);
        call("/api/social/apple", once, null, 403);   // 코드 재사용
        Map<String, Object> need = data(call("/api/social/apple", appleLogin("apple-010", null, ",\"name\":\"테스트소셜\""), null, 200));
        assertEquals("agree_required", need.get("result"));
        Map<String, Object> done = data(call("/api/social/apple", "{\"signup_ticket\":\"" + need.get("signup_ticket") + "\"" + AG + "}", null, 200));
        assertEquals(true, done.get("is_new"));
        assertEquals(2, jdbc.sql("select count(*) from users where name = '테스트소셜' or id in (select user_id from user_social_accounts where provider_user_id = 'apple-009')").query(Long.class).single());
        assertEquals(0, jdbc.sql("select count(*) from user_social_accounts where provider_user_id in ('apple-002','apple-003','apple-004','apple-005','apple-006')").query(Long.class).single());
        assertEquals(List.of(), appleSecretErrors);
    }

    @Test
    void contactSaveNeedsConsumedVerificationAndUniqueNumber() throws Exception {
        long id = newUser("테스트소셜", null, false);
        String token = jwt.issue(AccountType.USER, id, "http://x/api/users/me/contact");
        call("/api/users/me/contact", "{\"contact\":\"01077770003\"}", token, 403);   // 인증 기록 없음
        assertEquals(1, jdbc.sql("select count(*) from users where id = :i and contact is null").param("i", id).query(Long.class).single());
        jdbc.sql("insert into contact_verifications (contact, account_type, code, verified_at, created_at, updated_at) values ('01077770003', 'user', '1', now(), now(), now())").update();
        call("/api/users/me/contact", "{\"contact\":\"01077770003\"}", token, 200);
        assertEquals("01077770003", jdbc.sql("select contact from users where id = :i").param("i", id).query(String.class).single());
        assertEquals(0, jdbc.sql("select count(*) from contact_verifications where contact = '01077770003'").query(Long.class).single());
        call("/api/users/me/contact", "{\"contact\":\"01077770004\"}", token, 403);   // 이미 번호가 있다
        long other = newUser("테스트소셜", null, false);
        String t2 = jwt.issue(AccountType.USER, other, "http://x/api/users/me/contact");
        jdbc.sql("insert into contact_verifications (contact, account_type, code, verified_at, created_at, updated_at) values ('01077770003', 'user', '1', now(), now(), now())").update();
        call("/api/users/me/contact", "{\"contact\":\"01077770003\"}", t2, 403);   // 다른 회원이 가진 번호
        call("/api/users/me/contact", "{\"contact\":\"abc\"}", t2, 422);
    }

    @Test
    void centerUsersAsksForPhoneVerificationWhenNumberless() throws Exception {
        long id = newUser("테스트소셜", null, false);
        String token = jwt.issue(AccountType.USER, id, "http://x/api/center-users");
        Map<String, Object> m = call("/api/center-users", "{\"center_id\":1,\"agrees\":{\"third_party\":true}}", token, 422);
        assertEquals("휴대폰 인증이 필요합니다", m.get("message"));
        call("/api/center-users", "{}", token, 422);   // 검증이 먼저
    }

    @Test
    void kakaoLinkAttachesOnceAndRefusesTakenAccount() throws Exception {
        long a = newUser("테스트소셜", null, false);
        long b = newUser("테스트소셜", null, false);
        String ta = jwt.issue(AccountType.USER, a, "http://x/api/social/kakao/link");
        String tb = jwt.issue(AccountType.USER, b, "http://x/api/social/kakao/link");
        call("/api/social/kakao/link", kakaoBody("t-nophone", ""), ta, 200);
        call("/api/social/kakao/link", kakaoBody("t-nophone", ""), ta, 200);   // 같은 계정이면 그대로 (새 코드)
        call("/api/social/kakao/link", kakaoBody("t-nophone", ""), tb, 403);   // 다른 계정이 가졌다
        call("/api/social/kakao/link", kakaoBody("t-phone-new", ""), ta, 403);   // 이 계정엔 이미 다른 카카오가 있다
        call("/api/social/kakao/link", kakaoBody("t-nophone", ""), null, 401);
    }
}
