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
    static final Map<String, String> kakaoAccounts = new ConcurrentHashMap<>();   // 토큰 -> 그 토큰에 돌려줄 kakao_account
    static final Map<String, Map<String, Object>> appleClaims = new ConcurrentHashMap<>();   // sub -> id_token 에 더할 값

    static final List<Map<String, String>> revoked = new CopyOnWriteArrayList<>();
    static volatile boolean revokeFails;
    static final List<Map<String, String>> unlinked = new CopyOnWriteArrayList<>();   // 카카오 연결 끊기 요청 (Authorization, 본문)
    static volatile boolean unlinkFails;

    /** client_secret 이 약속한 ES256 JWT 인지 (서명, kid, iss=팀, sub=클라이언트, aud, 5분 안에 만료) */
    static boolean secretOk(String secret) {
        try {
            SignedJWT sj = SignedJWT.parse(secret);
            JWTClaimsSet c = sj.getJWTClaimsSet();
            boolean ok = sj.verify(new ECDSAVerifier(appleSecretKey.toECPublicKey())) && "KEY1".equals(sj.getHeader().getKeyID()) && JWSAlgorithm.ES256.equals(sj.getHeader().getAlgorithm())
                    && "TEAM1".equals(c.getIssuer()) && AUD.equals(c.getSubject()) && c.getAudience().contains("https://appleid.apple.com")
                    && c.getExpirationTime().getTime() <= System.currentTimeMillis() + 360_000 && c.getExpirationTime().getTime() >= System.currentTimeMillis();
            if (!ok) {
                appleSecretErrors.add("client_secret 내용이 다름");
            }
            return ok;
        } catch (Exception e) {
            appleSecretErrors.add("client_secret 읽기 실패");
            return false;
        }
    }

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
            kakao.createContext("/v1/user/unlink", ex -> {
                Map<String, String> f = form(new String(readAll(ex), StandardCharsets.UTF_8));
                Map<String, String> rec = new java.util.HashMap<>(f);
                rec.put("authorization", String.valueOf(ex.getRequestHeaders().getFirst("Authorization")));
                rec.put("method", ex.getRequestMethod());
                unlinked.add(rec);
                if (unlinkFails) {
                    reply(ex, 500, "{}");
                } else {
                    reply(ex, 200, "{\"id\":" + f.get("target_id") + "}");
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
                reply(ex, 200, "{\"id\":" + idOf(t) + ",\"kakao_account\":" + kakaoAccounts.getOrDefault(t, acc) + "}");
            });
            kakao.start();
            keys = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            keys.createContext("/keys", ex -> reply(ex, 200, new JWKSet(signing.toPublicJWK()).toString()));
            keys.createContext("/auth/token", ex -> {
                Map<String, String> f = form(new String(readAll(ex), StandardCharsets.UTF_8));
                if (!secretOk(f.getOrDefault("client_secret", ""))) {
                    reply(ex, 400, "{\"error\":\"invalid_client\"}");
                    return;
                }
                String idToken = appleCodes.remove(f.getOrDefault("code", ""));
                if (idToken == null || !AUD.equals(f.get("client_id")) || !APPLE_CB.equals(f.get("redirect_uri")) || !"authorization_code".equals(f.get("grant_type"))) {
                    reply(ex, 400, "{\"error\":\"invalid_grant\"}");
                } else {
                    reply(ex, 200, "{\"id_token\":\"" + idToken + "\",\"access_token\":\"x\",\"refresh_token\":\"rt-" + f.get("code") + "\"}");
                }
            });
            keys.createContext("/auth/revoke", ex -> {
                Map<String, String> f = form(new String(readAll(ex), StandardCharsets.UTF_8));
                if (!secretOk(f.getOrDefault("client_secret", "")) || !AUD.equals(f.get("client_id"))) {
                    reply(ex, 400, "{\"error\":\"invalid_client\"}");
                    return;
                }
                revoked.add(Map.of("token", f.getOrDefault("token", ""), "hint", f.getOrDefault("token_type_hint", "")));
                if (revokeFails) {
                    reply(ex, 500, "{}");
                } else {
                    reply(ex, 200, "");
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
        r.add("prot.kakao.admin-key", () -> "adminkey");
        String ak = "http://127.0.0.1:" + keys.getAddress().getPort();
        r.add("prot.apple.keys-url", () -> ak + "/keys");
        r.add("prot.apple.auth-base", () -> ak);
        r.add("prot.apple.client-id", () -> AUD);
        r.add("prot.apple.team-id", () -> "TEAM1");
        r.add("prot.apple.key-id", () -> "KEY1");
        r.add("prot.apple.private-key", () -> applePem);
        r.add("prot.apple.redirect-uris", () -> APPLE_CB);
        r.add("prot.social.token-key", () -> java.util.Base64.getEncoder().encodeToString(new byte[32]));
    }

    @AfterAll
    static void stop() {
        kakao.stop(0);
        keys.stop(0);
    }

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @Autowired JwtIssuer jwt;
    @Autowired SignupTicket tickets;
    @Autowired org.springframework.transaction.support.TransactionTemplate tx;
    final JsonMapper json = JsonMapper.builder().build();

    @AfterEach
    void clean() {
        revoked.clear();
        revokeFails = false;
        unlinked.clear();
        unlinkFails = false;
        kakaoAccounts.clear();
        appleClaims.clear();
        jdbc.sql("delete from consent_records where account_type = 'user' and account_id in (select user_id from user_social_accounts where provider_user_id like 'apple-%') and account_id in (select id from users where name = '회원')").update();
        jdbc.sql("delete from users where name = '회원' and id in (select user_id from user_social_accounts where provider_user_id like 'apple-%')").update();
        jdbc.sql("delete from conversation_reports where conversation_id in (select id from conversations where center_id in (select id from centers where name = '트소셜점'))").update();
        jdbc.sql("delete from messages where conversation_id in (select id from conversations where center_id in (select id from centers where name = '트소셜점'))").update();
        jdbc.sql("delete from conversations where center_id in (select id from centers where name = '트소셜점')").update();
        jdbc.sql("delete from centers where name = '트소셜점'").update();
        jdbc.sql("delete from owners where name = '트소셜대표'").update();
        jdbc.sql("delete from trainer_social_accounts where provider_user_id like '9000%' or provider_user_id like 'apple-%'").update();
        jdbc.sql("delete from trainer_profiles where trainer_id in (select id from trainers where name = '트소셜')").update();
        jdbc.sql("delete from trainers where name = '트소셜'").update();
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

    /** DB 서버의 시간대(CI 는 UTC)와 상관없이 앱이 쓰는 서울 시각 */
    static String seoul() {
        return java.time.LocalDateTime.now(java.time.ZoneId.of("Asia/Seoul")).withNano(0).toString().replace('T', ' ');
    }

    long userCount(String where) {
        return jdbc.sql("select count(*) from users where " + where).query(Long.class).single();
    }

    long newUser(String name, String contact, boolean suspended) {
        jdbc.sql("insert into users (name, contact, suspended_at, created_at, updated_at) values (:n, :c, :s, '" + seoul() + "', '" + seoul() + "')")
                .param("n", name).param("c", contact, java.sql.Types.VARCHAR).param("s", suspended ? LocalDateTime.now() : null, java.sql.Types.TIMESTAMP).update();
        return jdbc.sql("select max(id) from users").query(Long.class).single();
    }

    String appleToken(RSAKey key, String aud, String iss, long expMs, String nonce, String sub) throws Exception {
        JWTClaimsSet.Builder c = new JWTClaimsSet.Builder().issuer(iss).audience(aud).subject(sub).expirationTime(new Date(expMs));
        if (nonce != null) {
            c.claim("nonce", nonce);
        }
        appleClaims.getOrDefault(sub, Map.of()).forEach(c::claim);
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
        jdbc.sql("update users set suspended_at = '" + seoul() + "' where name = '번호없음'").update();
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
        jdbc.sql("insert into contact_verifications (contact, account_type, code, verified_at, created_at, updated_at) values ('01077770003', 'user', '1', '" + seoul() + "', '" + seoul() + "', '" + seoul() + "')").update();
        call("/api/users/me/contact", "{\"contact\":\"01077770003\"}", token, 200);
        assertEquals("01077770003", jdbc.sql("select contact from users where id = :i").param("i", id).query(String.class).single());
        assertEquals(0, jdbc.sql("select count(*) from contact_verifications where contact = '01077770003'").query(Long.class).single());
        call("/api/users/me/contact", "{\"contact\":\"01077770004\"}", token, 403);   // 이미 번호가 있다
        long other = newUser("테스트소셜", null, false);
        String t2 = jwt.issue(AccountType.USER, other, "http://x/api/users/me/contact");
        jdbc.sql("insert into contact_verifications (contact, account_type, code, verified_at, created_at, updated_at) values ('01077770003', 'user', '1', '" + seoul() + "', '" + seoul() + "', '" + seoul() + "')").update();
        assertEquals("link_required", data(call("/api/users/me/contact", "{\"contact\":\"01077770003\"}", t2, 200)).get("result"));   // 다른 회원이 가진 번호: 병합하지 않고 확인을 요구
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

    @Test
    void marketingConsentAndNameRules() throws Exception {
        call("/api/social/kakao", kakaoBody("t-nophone", ",\"agrees\":{\"age\":true,\"terms\":true,\"privacy\":true,\"marketing\":\"x\"}"), null, 422);
        assertEquals(0, userCount("name = '번호없음'"));
        call("/api/social/kakao", kakaoBody("t-nophone", ",\"agrees\":{\"age\":true,\"terms\":true,\"privacy\":true,\"marketing\":true}"), null, 200);
        assertEquals(1, userCount("name = '번호없음' and marketing_agreed_at is not null"));
        assertEquals(2, jdbc.sql("select count(*) from consent_records where account_type = 'user' and document in ('USER_TERMS','MARKETING') and account_id = (select id from users where name = '번호없음')").query(Long.class).single());
        // 마케팅 없이 가입하면 기록하지 않는다. 이름이 50자를 넘으면 기본값
        call("/api/social/apple", appleLogin("apple-020", null, ",\"name\":\"" + "가".repeat(51) + "\"" + AG), null, 200);
        assertEquals(1, jdbc.sql("select count(*) from users where name = '회원' and marketing_agreed_at is null and id = (select user_id from user_social_accounts where provider_user_id = 'apple-020')").query(Long.class).single());
        assertEquals(1, jdbc.sql("select count(*) from consent_records where account_type = 'user' and account_id = (select user_id from user_social_accounts where provider_user_id = 'apple-020')").query(Long.class).single());
        jdbc.sql("delete from consent_records where account_type = 'user' and account_id = (select user_id from user_social_accounts where provider_user_id = 'apple-020')").update();
        jdbc.sql("delete from users where id = (select user_id from user_social_accounts where provider_user_id = 'apple-020')").update();
    }

    @Test
    void locationConsentIsRecordedOnlyWhenChosen() throws Exception {
        call("/api/social/kakao", kakaoBody("t-nophone", ",\"agrees\":{\"age\":true,\"terms\":true,\"privacy\":true,\"location\":\"x\"}"), null, 422);
        call("/api/social/kakao", kakaoBody("t-nophone", ",\"agrees\":{\"age\":\"1\",\"terms\":\"1\",\"privacy\":\"1\",\"location\":\"1\"}"), null, 200);
        assertEquals(1, userCount("name = '번호없음' and location_agreed_at is not null and marketing_agreed_at is null"));
        assertEquals(2, jdbc.sql("select count(*) from consent_records where account_type = 'user' and document in ('USER_TERMS','LOCATION_TERMS') and account_id = (select id from users where name = '번호없음')").query(Long.class).single());
    }

    /** 웹 화면의 multipart(agrees[age]=1 ...)는 RequestNormalizeFilter 가 모든 값이 문자열인 중첩 JSON 으로 바꿔 준다 (MockMvc 는 multipart 본문을 풀지 않아 그 결과 모양으로 시험한다) */
    @Test
    void normalizedMultipartShapeWorks() throws Exception {
        call("/api/social/kakao", kakaoBody("t-nophone", ",\"guest_id\":\"g-1\",\"agrees\":{\"age\":\"1\",\"terms\":\"1\",\"privacy\":\"1\",\"marketing\":\"0\"}"), null, 200);
        assertEquals(1, userCount("name = '번호없음' and marketing_agreed_at is null"));
    }

    long socialUser(String provider, String puid, String name, String contact) {
        long id = newUser(name, contact, false);
        jdbc.sql("insert into user_social_accounts (user_id, provider, provider_user_id, created_at, updated_at) values (:u, :p, :i, '" + seoul() + "', '" + seoul() + "')").param("u", id).param("p", provider).param("i", puid).update();
        return id;
    }

    void verified(String contact) {
        jdbc.sql("insert into contact_verifications (contact, account_type, code, verified_at, created_at, updated_at) values (:c, 'user', '1', '" + seoul() + "', '" + seoul() + "', '" + seoul() + "')").param("c", contact).update();
    }

    @SuppressWarnings("unchecked")
    @Test
    void contactOfExistingMemberAsksToLinkThenMerges() throws Exception {
        long target = socialUser("KAKAO", "9000111", "테스트소셜", "01077770005");
        long cur = socialUser("APPLE", "apple-030", "회원", null);
        String tc = jwt.issue(AccountType.USER, cur, "http://x/");
        verified("01077770005");
        Map<String, Object> d = data(call("/api/users/me/contact", "{\"contact\":\"01077770005\",\"name\":\"새이름\"}", tc, 200));
        assertEquals("link_required", d.get("result"));
        assertEquals("010-****-0005", d.get("masked_contact"));
        assertEquals("테스트소셜", d.get("name"));   // 번호 주인 계정의 이름 (현재 계정의 새 이름이 아니다)
        assertEquals(List.of("KAKAO", "PHONE"), d.get("providers"));
        String ticket = (String) d.get("link_ticket");
        assertEquals(0, jdbc.sql("select count(*) from contact_verifications where contact = '01077770005'").query(Long.class).single());
        assertEquals(1, jdbc.sql("select count(*) from users where id = :i and contact is null and name = '회원'").param("i", cur).query(Long.class).single());
        // 다른 회원의 토큰, 변조된 티켓은 403
        call("/api/users/me/contact/merge", "{\"link_ticket\":\"" + ticket + "\"}", jwt.issue(AccountType.USER, target, "http://x/"), 403);
        call("/api/users/me/contact/merge", "{\"link_ticket\":\"" + ticket + "x\"}", tc, 403);
        call("/api/users/me/contact/merge", "{}", tc, 422);
        // 대상이 정지되면 거절
        jdbc.sql("update users set suspended_at = '" + seoul() + "' where id = :i").param("i", target).update();
        call("/api/users/me/contact/merge", "{\"link_ticket\":\"" + ticket + "\"}", tc, 403);
        jdbc.sql("update users set suspended_at = null where id = :i").param("i", target).update();
        // 지금 계정에 이용 기록이 있으면 거절
        jdbc.sql("update users set xp = 5 where id = :i").param("i", cur).update();
        call("/api/users/me/contact/merge", "{\"link_ticket\":\"" + ticket + "\"}", tc, 403);
        jdbc.sql("update users set xp = 0 where id = :i").param("i", cur).update();
        Map<String, Object> ok = data(call("/api/users/me/contact/merge", "{\"link_ticket\":\"" + ticket + "\"}", tc, 200));
        assertEquals("signed_in", ok.get("result"));
        assertEquals(false, ok.get("is_new"));
        assertNotNull(ok.get("token"));
        assertEquals(0, userCount("id = " + cur));
        assertEquals(2, jdbc.sql("select count(*) from user_social_accounts where user_id = :i").param("i", target).query(Long.class).single());
        call("/api/users/me/contact/merge", "{\"link_ticket\":\"" + ticket + "\"}", tc, 401);   // 지운 계정의 토큰은 더 못 쓴다
    }

    @Test
    void mergeRefusesWhenTargetAlreadyHasSameProvider() throws Exception {
        long target = socialUser("APPLE", "apple-031", "테스트소셜", "01077770006");
        long cur = socialUser("APPLE", "apple-032", "회원", null);
        String tc = jwt.issue(AccountType.USER, cur, "http://x/");
        verified("01077770006");
        String ticket = (String) data(call("/api/users/me/contact", "{\"contact\":\"01077770006\"}", tc, 200)).get("link_ticket");
        call("/api/users/me/contact/merge", "{\"link_ticket\":\"" + ticket + "\"}", tc, 403);
        assertEquals(1, userCount("id = " + cur));
        assertEquals(1, jdbc.sql("select count(*) from user_social_accounts where user_id = :i").param("i", target).query(Long.class).single());
        // 정지된 번호 주인에게는 link_required 도 주지 않는다
        jdbc.sql("update users set suspended_at = '" + seoul() + "' where id = :i").param("i", target).update();
        verified("01077770006");
        call("/api/users/me/contact", "{\"contact\":\"01077770006\"}", tc, 403);
    }

    @Test
    void contactSaveFillsDefaultNameOnly() throws Exception {
        long a = newUser("회원", null, false);
        long b = newUser("테스트소셜", null, false);
        verified("01077770007");
        call("/api/users/me/contact", "{\"contact\":\"01077770007\",\"name\":\"홍길동\"}", jwt.issue(AccountType.USER, a, "http://x/"), 200);
        assertEquals(1, userCount("id = " + a + " and name = '홍길동'"));
        verified("01077770008");
        call("/api/users/me/contact", "{\"contact\":\"01077770008\",\"name\":\"홍길동\"}", jwt.issue(AccountType.USER, b, "http://x/"), 200);
        assertEquals(1, userCount("id = " + b + " and name = '테스트소셜'"));
        jdbc.sql("update users set name = '테스트소셜' where id = :i").param("i", a).update();
    }

    @Test
    void appleLinkAttaches() throws Exception {
        long a = newUser("테스트소셜", null, false);
        String ta = jwt.issue(AccountType.USER, a, "http://x/");
        call("/api/social/apple/link", appleLogin("apple-040", "n9", ",\"nonce\":\"n9\""), ta, 200);
        assertEquals(1, jdbc.sql("select count(*) from user_social_accounts where user_id = :i and provider = 'APPLE'").param("i", a).query(Long.class).single());
        call("/api/social/apple/link", appleLogin("apple-041", null, ""), ta, 403);   // 이미 다른 Apple
        long b = newUser("테스트소셜", null, false);
        call("/api/social/apple/link", appleLogin("apple-040", null, ""), jwt.issue(AccountType.USER, b, "http://x/"), 403);   // 남의 Apple
        call("/api/social/apple/link", appleLogin("apple-042", "bad", ",\"nonce\":\"n9\""), jwt.issue(AccountType.USER, b, "http://x/"), 403);   // nonce 틀림
        call("/api/social/apple/link", appleLogin("apple-043", null, ""), null, 401);
    }

    @Test
    void withdrawnSocialAccountRestoresWithTicket() throws Exception {
        call("/api/social/kakao", kakaoBody("t-nophone", AG), null, 200);
        jdbc.sql("update users set deleted_at = '" + seoul() + "', withdraw_reason = '그냥' where name = '번호없음'").update();
        Map<String, Object> w = data(call("/api/social/kakao", kakaoBody("t-nophone", ""), null, 200));
        assertEquals("withdrawn", w.get("result"));
        assertNull(w.get("token"));
        String ticket = (String) w.get("restore_ticket");
        assertNotNull(ticket);
        call("/api/social/restore", "{\"restore_ticket\":\"" + ticket + "x\"}", null, 403);
        call("/api/social/restore", "{\"restore_ticket\":\"" + w.get("signup_ticket") + "\"}", null, 403);
        Map<String, Object> ok = data(call("/api/social/restore", "{\"restore_ticket\":\"" + ticket + "\"}", null, 200));
        assertEquals("signed_in", ok.get("result"));
        assertEquals(false, ok.get("is_new"));
        assertEquals(true, ok.get("needs_contact"));
        assertEquals(1, userCount("name = '번호없음' and deleted_at is null and withdraw_reason is null"));
        call("/api/social/restore", "{\"restore_ticket\":\"" + ticket + "\"}", null, 403);   // 이미 복구했다
        // 7일이 지난 뒤에는 티켓이 있어도 403
        jdbc.sql("update users set deleted_at = '" + seoul() + "' where name = '번호없음'").update();
        String t2 = (String) data(call("/api/social/kakao", kakaoBody("t-nophone", ""), null, 200)).get("restore_ticket");
        jdbc.sql("update users set deleted_at = date_sub('" + seoul() + "', interval 8 day) where name = '번호없음'").update();
        call("/api/social/restore", "{\"restore_ticket\":\"" + t2 + "\"}", null, 403);
        assertEquals(1, userCount("name = '번호없음' and deleted_at is not null"));
        // 정지된 계정은 복구하지 못한다
        jdbc.sql("update users set deleted_at = '" + seoul() + "', suspended_at = '" + seoul() + "' where name = '번호없음'").update();
        call("/api/social/restore", "{\"restore_ticket\":\"" + t2 + "\"}", null, 403);
    }

    @Test
    void withdrawnMemberFoundByPhoneRestoresAndLinks() throws Exception {
        long id = newUser("테스트소셜", "01077770001", false);
        String before = jwt.issue(AccountType.USER, id, "http://x/");
        Thread.sleep(1100);
        jdbc.sql("update users set deleted_at = date_sub('" + seoul() + "', interval 1 day) where id = :i").param("i", id).update();
        Map<String, Object> w = data(call("/api/social/kakao", kakaoBody("t-phone-existing", ""), null, 200));
        assertEquals("withdrawn", w.get("result"));
        Map<String, Object> ok = data(call("/api/social/restore", "{\"restore_ticket\":\"" + w.get("restore_ticket") + "\"}", null, 200));
        assertEquals(false, ok.get("needs_contact"));
        assertEquals(1, jdbc.sql("select count(*) from user_social_accounts where user_id = :i and provider = 'KAKAO'").param("i", id).query(Long.class).single());
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/users/me").header("Authorization", "Bearer " + before)).andExpect(status().isUnauthorized());
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/users/me").header("Authorization", "Bearer " + ok.get("token"))).andExpect(status().isOk());
    }

    String codeOf(String body) {
        var m = java.util.regex.Pattern.compile("\"code\":\"([^\"]+)\"").matcher(body);
        m.find();
        return m.group(1);
    }

    String storedToken(String puid) {
        return jdbc.sql("select provider_refresh_token from user_social_accounts where provider_user_id = :i").param("i", puid).query((rs, n) -> rs.getString(1)).list().get(0);
    }

    void withdraw(long id, int expected) throws Exception {
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete("/api/users").contentType("application/json").content("{\"withdraw_reason\":\"ETC\"}")
                .header("Authorization", "Bearer " + jwt.issue(AccountType.USER, id, "http://x/api/users"))).andExpect(status().is(expected));
    }

    @Test
    void appleTokenIsStoredEncryptedAndRevokedOnWithdrawal() throws Exception {
        String body = appleLogin("apple-050", null, AG);
        call("/api/social/apple", body, null, 200);
        String stored = storedToken("apple-050");
        assertNotNull(stored);
        assertEquals(false, stored.contains("rt-"));
        long id = jdbc.sql("select user_id from user_social_accounts where provider_user_id = 'apple-050'").query(Long.class).single();
        withdraw(id, 200);
        assertEquals(1, revoked.size());
        assertEquals("rt-" + codeOf(body), revoked.get(0).get("token"));
        assertEquals("refresh_token", revoked.get(0).get("hint"));
        assertNull(storedToken("apple-050"));
        assertEquals(1, jdbc.sql("select count(*) from users where id = :i and deleted_at is not null").param("i", id).query(Long.class).single());   // 탈퇴는 됐다
        assertEquals(1, jdbc.sql("select count(*) from user_social_accounts where provider_user_id = 'apple-050'").query(Long.class).single());   // sub 연결은 복구용으로 남는다
        assertEquals(List.of(), appleSecretErrors);
    }

    @Test
    void withdrawalSucceedsEvenWhenRevocationFails() throws Exception {
        call("/api/social/apple", appleLogin("apple-051", null, AG), null, 200);
        long id = jdbc.sql("select user_id from user_social_accounts where provider_user_id = 'apple-051'").query(Long.class).single();
        revokeFails = true;
        withdraw(id, 200);
        assertEquals(1, revoked.size());
        assertNotNull(storedToken("apple-051"));   // 실패하면 토큰을 남긴다
        assertEquals(1, jdbc.sql("select count(*) from users where id = :i and deleted_at is not null").param("i", id).query(Long.class).single());
    }

    @Test
    void tokenSurvivesTheSignupTicketAndRefreshesOnLogin() throws Exception {
        String first = appleLogin("apple-052", null, "");
        Map<String, Object> need = data(call("/api/social/apple", first, null, 200));
        assertEquals("agree_required", need.get("result"));
        assertEquals(false, need.get("signup_ticket").toString().contains("rt-"));
        call("/api/social/apple", "{\"signup_ticket\":\"" + need.get("signup_ticket") + "\"" + AG + "}", null, 200);
        String s1 = storedToken("apple-052");
        assertNotNull(s1);
        String second = appleLogin("apple-052", null, "");
        call("/api/social/apple", second, null, 200);
        assertEquals(false, s1.equals(storedToken("apple-052")));   // 새 로그인의 토큰으로 바뀐다 (nonce 가 달라 암호문도 다르다)
        long id = jdbc.sql("select user_id from user_social_accounts where provider_user_id = 'apple-052'").query(Long.class).single();
        withdraw(id, 200);
        assertEquals("rt-" + codeOf(second), revoked.get(0).get("token"));
    }

    @Test
    void cryptoIsOffWithoutKeyAndRejectsTampering() {
        SocialTokenCrypto off = new SocialTokenCrypto("");
        assertEquals(false, off.enabled());
        assertNull(off.encrypt("x"));
        assertNull(new SocialTokenCrypto("not-base64!!").encrypt("x"));
        assertNull(new SocialTokenCrypto(java.util.Base64.getEncoder().encodeToString(new byte[16])).encrypt("x"));
        SocialTokenCrypto on = new SocialTokenCrypto(java.util.Base64.getEncoder().encodeToString(new byte[32]));
        String c = on.encrypt("secret-token");
        assertEquals("secret-token", on.decrypt(c));
        assertNull(on.decrypt(c.substring(0, c.length() - 4) + "AAAA"));
        assertNull(new SocialTokenCrypto(java.util.Base64.getEncoder().encodeToString(new byte[32]) .replace('A', 'B')).decrypt(c));
    }

    // ---- 소셜 연결 관리 ----

    String bearer(long id) {
        return jwt.issue(AccountType.USER, id, "http://x/api/social");
    }

    org.springframework.test.web.servlet.ResultActions getLinks(long id) throws Exception {
        return mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/social/links").header("Authorization", "Bearer " + bearer(id)).header("X-Real-IP", "10.9.9." + ip.getAndIncrement()));
    }

    org.springframework.test.web.servlet.ResultActions deleteLink(long id, String provider) throws Exception {
        return mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete("/api/social/" + provider + "/link").header("Authorization", "Bearer " + bearer(id)).header("X-Real-IP", "10.9.9." + ip.getAndIncrement()));
    }

    long linkCount(long userId) {
        return jdbc.sql("select count(*) from user_social_accounts where user_id = :u").param("u", userId).query(Long.class).single();
    }

    void addApple(long userId, String sub, String enc) {
        jdbc.sql("insert into user_social_accounts (user_id, provider, provider_user_id, provider_refresh_token, created_at, updated_at) values (:u, 'APPLE', :s, :t, :n, :n)")
                .param("u", userId).param("s", sub).param("t", enc, java.sql.Types.VARCHAR).param("n", seoul()).update();
    }

    @Test
    void linksListsMyProvidersInFixedOrderOnly() throws Exception {
        long id = ((Number) data(call("/api/social/kakao", kakaoBody("t-nophone", AG), null, 200)).get("user_id") instanceof Number n ? n : jdbc.sql("select user_id from user_social_accounts where provider = 'KAKAO' and user_id in (select id from users where name = '번호없음')").query(Long.class).single()).longValue();
        long other = newUser("테스트소셜", "01077770001", false);
        addApple(other, "apple-other", null);
        getLinks(id).andExpect(status().isOk()).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.providers.length()").value(1))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.providers[0]").value("KAKAO"));
        addApple(id, "apple-mine", null);
        getLinks(id).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.providers[0]").value("KAKAO"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.providers[1]").value("APPLE"));
        getLinks(other).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.providers.length()").value(1))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.providers[0]").value("APPLE"));
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/social/links").header("X-Real-IP", "10.9.9.200")).andExpect(status().isUnauthorized());
    }

    @Test
    void lastLinkOfNumberlessAccountCannotBeUnlinked() throws Exception {
        call("/api/social/kakao", kakaoBody("t-nophone", AG), null, 200);
        long id = jdbc.sql("select user_id from user_social_accounts where provider = 'KAKAO'").query(Long.class).single();
        String body = deleteLink(id, "kakao").andExpect(status().isForbidden()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertEquals(true, body.contains("휴대폰 번호를 인증한 뒤 해제할 수 있습니다."));
        assertEquals(1, linkCount(id));
        assertEquals(0, unlinked.size());
        addApple(id, "apple-second", null);   // 연결이 둘이면 하나는 해제된다
        deleteLink(id, "apple").andExpect(status().isOk());
        assertEquals(1, linkCount(id));
    }

    @Test
    void missingProviderLinkIs404() throws Exception {
        long id = newUser("테스트소셜", "01077770001", false);
        deleteLink(id, "kakao").andExpect(status().isNotFound());
        deleteLink(id, "apple").andExpect(status().isNotFound());
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete("/api/social/google/link").header("Authorization", "Bearer " + bearer(id)).header("X-Real-IP", "10.9.9.201")).andExpect(status().is4xxClientError());
    }

    @Test
    void unlinkingKakaoDeletesRowCallsKakaoAndNextLoginIsNewSignup() throws Exception {
        long id = newUser("테스트소셜", "01077770001", false);
        call("/api/social/kakao", kakaoBody("t-phone-existing", ""), null, 200);   // 같은 번호 회원에게 연결됨
        String puid = jdbc.sql("select provider_user_id from user_social_accounts where user_id = :u").param("u", id).query(String.class).single();
        deleteLink(id, "kakao").andExpect(status().isOk());
        assertEquals(0, linkCount(id));
        assertEquals(1, unlinked.size());
        assertEquals("KakaoAK adminkey", unlinked.get(0).get("authorization"));
        assertEquals(puid, unlinked.get(0).get("target_id"));
        assertEquals("user_id", unlinked.get(0).get("target_id_type"));
        // 해제된 카카오 id 로 다시 로그인하면 (번호도 같은 번호면 연결, 번호 없는 토큰이면) 새 계정 가입 흐름
        Map<String, Object> again = data(call("/api/social/kakao", kakaoBody("t-nophone-re", ""), null, 200));
        assertEquals("agree_required", again.get("result"));
    }

    @Test
    void unlinkSucceedsEvenWhenKakaoFails() throws Exception {
        long id = newUser("테스트소셜", "01077770001", false);
        jdbc.sql("insert into user_social_accounts (user_id, provider, provider_user_id, created_at, updated_at) values (:u, 'KAKAO', '9000000000777', :n, :n)").param("u", id).param("n", seoul()).update();
        unlinkFails = true;
        deleteLink(id, "kakao").andExpect(status().isOk());
        assertEquals(0, linkCount(id));
        assertEquals(1, unlinked.size());
    }

    @Test
    void unlinkingAppleRevokesStoredTokenAndSucceedsEvenIfRevokeFails() throws Exception {
        String body = appleLogin("apple-060", null, AG);
        call("/api/social/apple", body, null, 200);
        long id = jdbc.sql("select user_id from user_social_accounts where provider_user_id = 'apple-060'").query(Long.class).single();
        jdbc.sql("update users set contact = '01077770009' where id = :u").param("u", id).update();
        deleteLink(id, "apple").andExpect(status().isOk());
        assertEquals(0, linkCount(id));
        assertEquals(1, revoked.size());
        assertEquals("rt-" + codeOf(body), revoked.get(0).get("token"));

        String body2 = appleLogin("apple-061", null, AG);
        call("/api/social/apple", body2, null, 200);
        long id2 = jdbc.sql("select user_id from user_social_accounts where provider_user_id = 'apple-061'").query(Long.class).single();
        jdbc.sql("update users set contact = '01077770008' where id = :u").param("u", id2).update();
        revokeFails = true;
        deleteLink(id2, "apple").andExpect(status().isOk());
        assertEquals(0, linkCount(id2));
    }

    @Test
    void withdrawalUnlinksKakaoButKeepsRowForRestore() throws Exception {
        call("/api/social/kakao", kakaoBody("t-nophone", AG), null, 200);
        long id = jdbc.sql("select user_id from user_social_accounts where provider = 'KAKAO'").query(Long.class).single();
        String puid = jdbc.sql("select provider_user_id from user_social_accounts where user_id = :u").param("u", id).query(String.class).single();
        withdraw(id, 200);
        assertEquals(1, unlinked.size());
        assertEquals("KakaoAK adminkey", unlinked.get(0).get("authorization"));
        assertEquals(puid, unlinked.get(0).get("target_id"));
        assertEquals("user_id", unlinked.get(0).get("target_id_type"));
        assertEquals("POST", unlinked.get(0).get("method"));
        assertEquals(1, linkCount(id));
    }

    @Test
    void withdrawalSucceedsWhenKakaoUnlinkFails() throws Exception {
        call("/api/social/kakao", kakaoBody("t-nophone", AG), null, 200);
        long id = jdbc.sql("select user_id from user_social_accounts where provider = 'KAKAO'").query(Long.class).single();
        unlinkFails = true;
        withdraw(id, 200);
        assertEquals(1, unlinked.size());
        assertEquals(1, userCount("id = " + id + " and deleted_at is not null"));
    }

    @Test
    void withoutAdminKeyKakaoUnlinkIsSkipped() throws Exception {
        String base = "http://127.0.0.1:" + kakao.getAddress().getPort();
        KakaoClient noKey = new KakaoClient(base, base, APP_ID, "restkey", "ksecret", CB, "");
        assertEquals(false, noKey.unlink("9000000000123"));
        assertEquals(0, unlinked.size());
        KakaoClient blank = new KakaoClient(base, base, APP_ID, "restkey", "ksecret", CB, "  ");
        assertEquals(false, blank.unlink("9000000000123"));
        assertEquals(0, unlinked.size());
        assertEquals(true, new KakaoClient(base, base, APP_ID, "restkey", "ksecret", CB, "adminkey").unlink("9000000000123"));
        assertEquals(false, new KakaoClient("http://127.0.0.1:1", base, APP_ID, "restkey", "ksecret", CB, "adminkey").unlink("9000000000123"));   // 서버가 없어도 예외 없이 false
    }

    // ---- 트레이너 소셜 로그인 ----

    static final AtomicInteger trainerSeq = new AtomicInteger(1000);

    /** 번호가 있는 트레이너 (이름 '트소셜'). deletedDaysAgo 가 0 이상이면 그만큼 전에 탈퇴한 계정 */
    long newTrainer(int deletedDaysAgo, boolean suspended) {
        int n = trainerSeq.getAndIncrement();
        jdbc.sql("insert into trainers (name, contact, trainer_code, deleted_at, suspended_at, created_at, updated_at) values ('트소셜', :c, :code, :d, :s, '" + seoul() + "', '" + seoul() + "')")
                .param("c", "0107778" + n).param("code", "S" + n).param("d", deletedDaysAgo >= 0 ? LocalDateTime.now(java.time.ZoneId.of("Asia/Seoul")).minusDays(deletedDaysAgo) : null, java.sql.Types.TIMESTAMP)
                .param("s", suspended ? LocalDateTime.now() : null, java.sql.Types.TIMESTAMP).update();
        long id = jdbc.sql("select max(id) from trainers").query(Long.class).single();
        jdbc.sql("insert into trainer_profiles (trainer_id, created_at, updated_at) values (:t, '" + seoul() + "', '" + seoul() + "')").param("t", id).update();
        return id;
    }

    String tbearer(long id) {
        return jwt.issue(AccountType.TRAINER, id, "http://x/api/trainer/social");
    }

    void trainerLink(long trainerId, String provider, String puid, String enc) {
        jdbc.sql("insert into trainer_social_accounts (trainer_id, provider, provider_user_id, provider_refresh_token, created_at, updated_at) values (:t, :p, :i, :e, :n, :n)")
                .param("t", trainerId).param("p", provider).param("i", puid).param("e", enc, java.sql.Types.VARCHAR).param("n", seoul()).update();
    }

    long trainerLinks(long trainerId) {
        return jdbc.sql("select count(*) from trainer_social_accounts where trainer_id = :t").param("t", trainerId).query(Long.class).single();
    }

    String trainerToken(String provider, String puid) {
        return jdbc.sql("select provider_refresh_token from trainer_social_accounts where provider = :p and provider_user_id = :i").param("p", provider).param("i", puid).query(String.class).optional().orElse(null);
    }

    /** link_required 응답의 티켓 */
    String ticketOf(Map<String, Object> m) {
        Map<String, Object> d = data(m);
        assertEquals("link_required", d.get("result"));
        assertNull(d.get("token"));
        return (String) d.get("link_ticket");
    }

    static String linkBody(String ticket) {
        return "{\"link_ticket\":\"" + ticket + "\"}";
    }

    @SuppressWarnings("unchecked")
    static Object trainerIdOf(Map<String, Object> signedIn) {
        return ((Map<String, Object>) signedIn.get("trainer")).get("id");
    }

    void withdrawTrainer(long id) throws Exception {
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete("/api/trainer/trainers").contentType("application/json").content("{\"withdraw_reason\":\"ETC\"}")
                .header("Authorization", "Bearer " + tbearer(id))).andExpect(status().isOk());
    }

    static String tamper(String ticket) {
        return ticket.substring(0, ticket.length() - 3) + (ticket.endsWith("AAA") ? "BBB" : "AAA");
    }

    @Test
    void trainerFirstLoginAsksToLinkThenKakaoAndAppleSignInToTheSameTrainer() throws Exception {
        long t = newTrainer(-1, false);
        String kt = ticketOf(call("/api/trainer/social/kakao", kakaoBody("t-nophone", ""), null, 200));
        call("/api/trainer/social/link", linkBody(kt), null, 401);   // 로그인 없이는 붙일 수 없다
        call("/api/trainer/social/link", linkBody(kt), jwt.issue(AccountType.USER, 1, "http://x/"), 401);   // 회원 토큰도 안 된다
        assertEquals(0, trainerLinks(t));
        assertEquals(true, data(call("/api/trainer/social/link", linkBody(kt), tbearer(t), 200)).get("linked"));
        Map<String, Object> k = data(call("/api/trainer/social/kakao", kakaoBody("t-nophone", ""), null, 200));
        assertEquals("signed_in", k.get("result"));
        assertNotNull(k.get("token"));
        assertEquals(t, ((Number) trainerIdOf(k)).longValue());
        // 카카오를 먼저 붙인 트레이너가 나중에 Apple 도 붙인다
        String at = ticketOf(call("/api/trainer/social/apple", appleLogin("apple-t1", null, ""), null, 200));
        call("/api/trainer/social/link", linkBody(at), tbearer(t), 200);
        assertEquals(2, trainerLinks(t));
        Map<String, Object> a = data(call("/api/trainer/social/apple", appleLogin("apple-t1", null, ""), null, 200));
        assertEquals("signed_in", a.get("result"));
        assertEquals(t, ((Number) trainerIdOf(a)).longValue());
        assertEquals(t, ((Number) trainerIdOf(data(call("/api/trainer/social/kakao", kakaoBody("t-nophone", ""), null, 200)))).longValue());
        assertEquals(1, jdbc.sql("select count(*) from trainers where name = '트소셜'").query(Long.class).single());
        assertEquals(0, userCount("name = '번호없음'"));   // 트레이너 로그인이 회원 계정을 만들지 않는다
    }

    @Test
    void trainerLoginRejectsBadCodes() throws Exception {
        call("/api/trainer/social/kakao", "{\"code\":\"bogus\",\"redirect_uri\":\"" + CB + "\"}", null, 403);
        call("/api/trainer/social/kakao", "{\"code\":\"c-t-nophone\",\"redirect_uri\":\"https://evil.test/cb\"}", null, 403);
        call("/api/trainer/social/kakao", "{\"redirect_uri\":\"" + CB + "\"}", null, 422);
        call("/api/trainer/social/apple", "{\"code\":\"nope\",\"redirect_uri\":\"" + APPLE_CB + "\"}", null, 403);
        call("/api/trainer/social/apple", "{}", null, 422);
        assertEquals(0, userCount("name = '번호없음'"));
    }

    @Test
    void trainerLinkRulesAndTicketPurpose() throws Exception {
        long a = newTrainer(-1, false);
        long b = newTrainer(-1, false);
        call("/api/trainer/social/link", linkBody(ticketOf(call("/api/trainer/social/kakao", kakaoBody("t-nophone", ""), null, 200))), tbearer(a), 200);
        // 이미 붙은 카카오 계정으로 로그인하면 바로 로그인되므로, 같은 계정의 티켓은 직접 만든다
        String again = tickets.issueFor("trainer_social_link", 600_000, Map.of("provider", "KAKAO", "puid", String.valueOf(idOf("t-nophone"))));
        call("/api/trainer/social/link", linkBody(again), tbearer(a), 200);   // 내 계정에 이미 있으면 그대로 성공
        assertEquals(1, trainerLinks(a));
        String taken = (String) call("/api/trainer/social/link", linkBody(again), tbearer(b), 403).get("message");
        assertEquals("이미 다른 계정에 연결된 카카오 계정입니다.", taken);
        String second = (String) call("/api/trainer/social/link", linkBody(ticketOf(call("/api/trainer/social/kakao", kakaoBody("t-phone-new", ""), null, 200))), tbearer(a), 403).get("message");
        assertEquals("이미 다른 카카오 계정이 연결된 계정입니다.", second);
        assertEquals(0, trainerLinks(b));
        // 티켓은 이 용도에서만 통한다: 만료, 변조, 회원 가입 티켓, 회원 복구 티켓, 알 수 없는 공급자
        String good = ticketOf(call("/api/trainer/social/apple", appleLogin("apple-t2", null, ""), null, 200));
        Map<String, Object> claims = Map.of("provider", "APPLE", "puid", "apple-t2");
        call("/api/trainer/social/link", linkBody(tickets.issueFor("trainer_social_link", -1000, claims)), tbearer(b), 403);
        call("/api/trainer/social/link", linkBody(tamper(good)), tbearer(b), 403);
        call("/api/trainer/social/link", linkBody(tickets.issueFor("social_signup", 600_000, claims)), tbearer(b), 403);
        call("/api/trainer/social/link", linkBody(tickets.issueFor("social_restore", 600_000, claims)), tbearer(b), 403);
        call("/api/trainer/social/link", linkBody(tickets.issueFor("trainer_social_link", 600_000, Map.of("provider", "NAVER", "puid", "x"))), tbearer(b), 403);
        call("/api/trainer/social/link", linkBody(tickets.issueFor("trainer_social_link", 600_000, Map.of("provider", "APPLE"))), tbearer(b), 403);
        call("/api/trainer/social/link", linkBody("not-a-ticket"), tbearer(b), 403);
        call("/api/trainer/social/link", "{}", tbearer(b), 422);
        assertEquals(0, trainerLinks(b));
        // 회원이 받은 가입 티켓(agree_required)으로는 트레이너를 붙일 수 없다
        String signup = (String) data(call("/api/social/apple", appleLogin("apple-t3", null, ""), null, 200)).get("signup_ticket");
        call("/api/trainer/social/link", linkBody(signup), tbearer(b), 403);
        // 트레이너 티켓으로는 회원 로그인을 마칠 수 없다
        call("/api/social/apple", "{\"signup_ticket\":\"" + good + "\"" + AG + "}", null, 403);
        assertEquals(true, good != null && trainerLinks(b) == 0);
    }

    @Test
    void trainerLinkedToWithdrawnOrSuspendedAccount() throws Exception {
        long gone = newTrainer(3, false);
        trainerLink(gone, "KAKAO", String.valueOf(idOf("t-nophone")), null);
        // 탈퇴한 계정에 연결된 소셜 로그인은 로그인시키지 않고 link_required (복구는 번호 로그인 화면)
        String ticket = ticketOf(call("/api/trainer/social/kakao", kakaoBody("t-nophone", ""), null, 200));
        long other = newTrainer(-1, false);
        call("/api/trainer/social/link", linkBody(ticket), tbearer(other), 403);   // 7일 안이라 복구될 수 있어 빼앗을 수 없다
        assertEquals(1, trainerLinks(gone));
        jdbc.sql("update trainers set deleted_at = :d where id = :id").param("d", LocalDateTime.now(java.time.ZoneId.of("Asia/Seoul")).minusDays(8)).param("id", gone).update();
        call("/api/trainer/social/link", linkBody(ticket), tbearer(other), 200);   // 7일이 지났으면 옛 연결을 지우고 붙인다
        assertEquals(0, trainerLinks(gone));
        assertEquals(1, trainerLinks(other));
        assertEquals(other, ((Number) trainerIdOf(data(call("/api/trainer/social/kakao", kakaoBody("t-nophone", ""), null, 200)))).longValue());
        // 정지한 계정은 번호 로그인과 같은 문구로 거절한다 (탈퇴했어도 정지가 먼저)
        long susp = newTrainer(-1, true);
        trainerLink(susp, "APPLE", "apple-t4", null);
        assertEquals("이용이 정지된 계정입니다.", call("/api/trainer/social/apple", appleLogin("apple-t4", null, ""), null, 403).get("message"));
        long suspGone = newTrainer(2, true);
        trainerLink(suspGone, "APPLE", "apple-t5", null);
        assertEquals("이용이 정지된 계정입니다.", call("/api/trainer/social/apple", appleLogin("apple-t5", null, ""), null, 403).get("message"));
    }

    /** 이 트레이너가 메시지를 보낸 대화에 상대가 낸, 처리하지 않은 신고를 만든다. 반환값은 신고 id */
    long pendingReportOn(long trainerId) {
        String n = String.valueOf(System.nanoTime());
        jdbc.sql("insert into owners (name, contact, email, password, created_at, updated_at) values ('트소셜대표', :c, :e, 'x', :now, :now)")
                .param("c", "0108" + n.substring(n.length() - 7)).param("e", n + "@t.kr").param("now", seoul()).update();
        long owner = jdbc.sql("select max(id) from owners").query(Long.class).single();
        jdbc.sql("insert into centers (owner_id, name, code, business_number, address, created_at, updated_at) values (:o, '트소셜점', :c, :b, '서울', :now, :now)")
                .param("o", owner).param("c", n.substring(n.length() - 5)).param("b", "ts" + n.substring(n.length() - 8)).param("now", seoul()).update();
        long center = jdbc.sql("select max(id) from centers").query(Long.class).single();
        jdbc.sql("insert into conversations (center_id, type, trainer_id, created_at, updated_at) values (:c, 'MEMBER_TRAINER', :t, :now, :now)").param("c", center).param("t", trainerId).param("now", seoul()).update();
        long conversation = jdbc.sql("select max(id) from conversations").query(Long.class).single();
        jdbc.sql("insert into messages (conversation_id, sender_type, sender_id, type, body, created_at, updated_at) values (:c, 'trainer', :t, 'TEXT', '글', :now, :now)").param("c", conversation).param("t", trainerId).param("now", seoul()).update();
        jdbc.sql("insert into conversation_reports (conversation_id, reason, created_at, updated_at) values (:c, 'ETC', :now, :now)").param("c", conversation).param("now", seoul()).update();
        return jdbc.sql("select max(id) from conversation_reports").query(Long.class).single();
    }

    @Test
    void trainerLinkOfSuspendedOrReportedOwnerIsNotMovedAndSuspendedTrainerCannotLink() throws Exception {
        String ticket = ticketOf(call("/api/trainer/social/kakao", kakaoBody("t-nophone", ""), null, 200));
        long other = newTrainer(-1, false);
        String taken = "이미 다른 계정에 연결된 카카오 계정입니다.";
        // 탈퇴하고 7일이 지났어도 정지한 계정이면 개인정보 삭제가 연결을 남겨 두므로 옮기지 않는다
        long susp = newTrainer(8, true);
        trainerLink(susp, "KAKAO", String.valueOf(idOf("t-nophone")), null);
        assertEquals(taken, call("/api/trainer/social/link", linkBody(ticket), tbearer(other), 403).get("message"));
        assertEquals(1, trainerLinks(susp));
        // 신고를 확인 중인 계정도 같다. 신고를 처리하면 옮겨진다
        jdbc.sql("delete from trainer_social_accounts where trainer_id = :t").param("t", susp).update();
        long reported = newTrainer(8, false);
        trainerLink(reported, "KAKAO", String.valueOf(idOf("t-nophone")), null);
        long report = pendingReportOn(reported);
        assertEquals(taken, call("/api/trainer/social/link", linkBody(ticket), tbearer(other), 403).get("message"));
        assertEquals(1, trainerLinks(reported));
        assertEquals(0, trainerLinks(other));
        jdbc.sql("update conversation_reports set handled_at = :n where id = :r").param("n", seoul()).param("r", report).update();
        call("/api/trainer/social/link", linkBody(ticket), tbearer(other), 200);
        assertEquals(0, trainerLinks(reported));
        assertEquals(1, trainerLinks(other));
    }

    /**
     * 토큰 검사(정지면 401)를 통과한 뒤 행 잠금에서 기다리는 사이에 계정이 정지되는 경우를 만든다:
     * 시험이 그 행을 잠가 두고 요청을 보낸 다음, 요청이 잠금에서 기다리면 정지를 적고 커밋한다. 요청의 응답 상태와 메시지를 돌려준다
     */
    Map<String, Object> linkWhileSuspendedDuringTheLock(String table, long id, String path, String body, String token, int expected) throws Exception {
        java.util.concurrent.CompletableFuture<Map<String, Object>> request = new java.util.concurrent.CompletableFuture<>();
        tx.executeWithoutResult(st -> {
            jdbc.sql("select id from " + table + " where id = :id for update").param("id", id).query().listOfRows();
            new Thread(() -> {
                try {
                    request.complete(call(path, body, token, expected));
                } catch (Throwable e) {
                    request.completeExceptionally(e);
                }
            }).start();
            for (int i = 0; i < 100 && jdbc.sql("select count(*) from information_schema.innodb_trx where trx_state = 'LOCK WAIT'").query(Long.class).single() == 0; i++) {
                try {
                    Thread.sleep(50);
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
            }
            jdbc.sql("update " + table + " set suspended_at = :n where id = :id").param("n", LocalDateTime.now()).param("id", id).update();
        });
        return request.get(10, java.util.concurrent.TimeUnit.SECONDS);
    }

    @Test
    void trainerLinkIsRefusedForATrainerSuspendedWhileWaitingForTheRowLock() throws Exception {
        long t = newTrainer(-1, false);
        String ticket = ticketOf(call("/api/trainer/social/apple", appleLogin("apple-p3t", null, ""), null, 200));
        assertEquals("이용이 정지된 계정입니다.", linkWhileSuspendedDuringTheLock("trainers", t, "/api/trainer/social/link", linkBody(ticket), tbearer(t), 403).get("message"));
        assertEquals(0, trainerLinks(t));
        call("/api/trainer/social/link", linkBody(ticket), tbearer(t), 401);   // 정지된 뒤에는 토큰 검사에서 막힌다
    }

    @Test
    void memberLinkIsRefusedForAMemberSuspendedWhileWaitingForTheRowLock() throws Exception {
        long m = newUser("테스트소셜", "0107777" + System.nanoTime() % 10000, false);
        String ticket = (String) data(call("/api/social/apple", appleLogin("apple-p3m", null, ""), null, 200)).get("signup_ticket");
        assertEquals("이용이 정지된 계정입니다.", linkWhileSuspendedDuringTheLock("users", m, "/api/social/apple/link", "{\"signup_ticket\":\"" + ticket + "\"}", bearer(m), 403).get("message"));
        assertEquals(0, linkCount(m));
    }

    @Test
    void trainerAppleTokenIsStoredEncryptedAndRefreshedOnLogin() throws Exception {
        long t = newTrainer(-1, false);
        String first = appleLogin("apple-t6", null, "");
        String ticket = ticketOf(call("/api/trainer/social/apple", first, null, 200));
        assertEquals(false, ticket.contains("rt-"));
        call("/api/trainer/social/link", linkBody(ticket), tbearer(t), 200);
        String s1 = trainerToken("APPLE", "apple-t6");
        assertNotNull(s1);
        assertEquals(false, s1.contains("rt-"));
        String second = appleLogin("apple-t6", null, "");
        call("/api/trainer/social/apple", second, null, 200);
        assertEquals(false, s1.equals(trainerToken("APPLE", "apple-t6")));
        withdrawTrainer(t);
        assertEquals(1, revoked.size());
        assertEquals("rt-" + codeOf(second), revoked.get(0).get("token"));
        assertNull(trainerToken("APPLE", "apple-t6"));
        assertEquals(1, trainerLinks(t));   // 연결 행은 7일 복구를 위해 남는다
    }

    @Test
    void trainerWithdrawalUnlinksKakaoAndKeepsWithdrawalOnFailure() throws Exception {
        long t = newTrainer(-1, false);
        call("/api/trainer/social/link", linkBody(ticketOf(call("/api/trainer/social/kakao", kakaoBody("t-nophone", ""), null, 200))), tbearer(t), 200);
        unlinkFails = true;
        withdrawTrainer(t);
        assertEquals(1, unlinked.size());
        assertEquals(String.valueOf(idOf("t-nophone")), unlinked.get(0).get("target_id"));
        assertEquals(1, jdbc.sql("select count(*) from trainers where id = :i and deleted_at is not null").param("i", t).query(Long.class).single());
    }

    /** 회원과 트레이너가 같은 Apple, 카카오 계정을 쓰면 한쪽이 탈퇴해도 다른 쪽이 쓰는 동안은 철회하지 않는다. 마지막 쪽이 정리한다 */
    @Test
    void sharedAccountIsRevokedOnlyByTheLastSide() throws Exception {
        for (boolean memberFirst : new boolean[] {true, false}) {
            revoked.clear();
            unlinked.clear();
            long t = newTrainer(-1, false);
            String mine = appleLogin("apple-s1", null, AG);
            long m = userIdOf(data(call("/api/social/apple", mine, null, 200)));
            call("/api/social/kakao", kakaoBody("t-nophone", AG), null, 200);   // 같은 사람의 회원 카카오도
            long m2 = jdbc.sql("select user_id from user_social_accounts where provider = 'KAKAO' and provider_user_id = :i").param("i", String.valueOf(idOf("t-nophone"))).query(Long.class).single();
            String trainerApple = appleLogin("apple-s1", null, "");
            call("/api/trainer/social/link", linkBody(ticketOf(call("/api/trainer/social/apple", trainerApple, null, 200))), tbearer(t), 200);
            call("/api/trainer/social/link", linkBody(ticketOf(call("/api/trainer/social/kakao", kakaoBody("t-nophone", ""), null, 200))), tbearer(t), 200);
            if (memberFirst) {
                withdraw(m, 200);
                if (m2 != m) {
                    withdraw(m2, 200);
                }
                assertEquals(0, revoked.size(), "트레이너가 쓰는 동안은 Apple 을 철회하지 않는다");
                assertEquals(0, unlinked.size(), "트레이너가 쓰는 동안은 카카오를 끊지 않는다");
                assertNotNull(storedToken("apple-s1"));
                withdrawTrainer(t);
                assertEquals(1, revoked.size());
                assertEquals("rt-" + codeOf(trainerApple), revoked.get(0).get("token"));
                assertEquals(1, unlinked.size());
            } else {
                withdrawTrainer(t);
                assertEquals(0, revoked.size(), "회원이 쓰는 동안은 Apple 을 철회하지 않는다");
                assertEquals(0, unlinked.size(), "회원이 쓰는 동안은 카카오를 끊지 않는다");
                assertNotNull(trainerToken("APPLE", "apple-s1"));
                withdraw(m, 200);
                if (m2 != m) {
                    withdraw(m2, 200);
                }
                assertEquals(1, revoked.size());
                assertEquals("rt-" + codeOf(mine), revoked.get(0).get("token"));
                assertEquals(1, unlinked.size());
            }
            clean();
        }
    }

    @Test
    void memberUnlinkRevokesAppleOnlyWhenTheTrainerSideIsGone() throws Exception {
        long t = newTrainer(-1, false);
        long m = userIdOf(data(call("/api/social/apple", appleLogin("apple-s2", null, AG), null, 200)));
        jdbc.sql("update users set contact = '01077779991' where id = :i").param("i", m).update();   // 번호가 있어야 마지막 연결도 해제된다
        call("/api/trainer/social/link", linkBody(ticketOf(call("/api/trainer/social/apple", appleLogin("apple-s2", null, ""), null, 200))), tbearer(t), 200);
        deleteLink(m, "apple").andExpect(status().isOk());
        assertEquals(0, revoked.size(), "트레이너가 같은 Apple 계정을 쓰는 동안은 철회하지 않는다");
        // 트레이너가 탈퇴한 뒤에는 회원 쪽이 마지막이다
        String again = appleLogin("apple-s2", null, "");
        call("/api/social/apple/link", again, bearer(m), 200);
        withdrawTrainer(t);
        assertEquals(0, revoked.size());   // 회원이 다시 붙였으니 아직 쓰는 중
        deleteLink(m, "apple").andExpect(status().isOk());
        assertEquals(1, revoked.size());
        assertEquals("rt-" + codeOf(again), revoked.get(0).get("token"));
    }

    // ---- 회원: 다른 공급자 로그인의 signup_ticket 으로 잇기 ----

    @SuppressWarnings("unchecked")
    static long userIdOf(Map<String, Object> signedIn) {
        return ((Number) ((Map<String, Object>) signedIn.get("user")).get("id")).longValue();
    }

    @Test
    void linkAcceptsTheSignupTicketOfAnotherProviderLogin() throws Exception {
        long m = userIdOf(data(call("/api/social/kakao", kakaoBody("t-nophone", AG), null, 200)));
        String ticket = (String) data(call("/api/social/apple", appleLogin("apple-l1", null, ""), null, 200)).get("signup_ticket");
        String kakaoTicket = (String) data(call("/api/social/kakao", kakaoBody("t-nophone-x", ""), null, 200)).get("signup_ticket");
        String trainerTicket = ticketOf(call("/api/trainer/social/apple", appleLogin("apple-l1b", null, ""), null, 200));
        for (String bad : List.of(kakaoTicket, tamper(ticket), tickets.issueFor("social_signup", -1000, Map.of("provider", "APPLE", "puid", "apple-l1")), trainerTicket)) {
            call("/api/social/apple/link", "{\"signup_ticket\":\"" + bad + "\"}", bearer(m), 403);   // 다른 공급자, 변조, 만료, 트레이너용
        }
        call("/api/social/apple/link", "{\"signup_ticket\":\"" + ticket + "\"}", null, 401);
        assertEquals(1, linkCount(m));
        assertEquals(true, data(call("/api/social/apple/link", "{\"signup_ticket\":\"" + ticket + "\"}", bearer(m), 200)).get("linked"));
        assertNotNull(storedToken("apple-l1"));
        Map<String, Object> a = data(call("/api/social/apple", appleLogin("apple-l1", null, ""), null, 200));
        assertEquals(m, userIdOf(a));
        assertEquals(false, a.get("is_new"));
        assertEquals(1, userCount("name = '번호없음'"));
    }

    // ---- 확인된 이메일로 같은 회원 잇기

    static void kakaoMail(String token, String email, boolean valid, boolean verified) {
        kakaoAccounts.put(token, "{\"has_phone_number\":false,\"profile\":{\"nickname\":\"테스트소셜\"},\"email\":\"" + email + "\",\"is_email_valid\":" + valid + ",\"is_email_verified\":" + verified + "}");
    }

    static void kakaoMail(String token, String email) {
        kakaoMail(token, email, true, true);
    }

    static void appleMail(String sub, String email) {
        appleClaims.put(sub, Map.of("email", email, "email_verified", "true", "is_private_email", "false"));
    }

    String emailOf(String puid) {
        return jdbc.sql("select email from user_social_accounts where provider_user_id = :i").param("i", puid).query((rs, n) -> rs.getString(1)).list().get(0);
    }

    long memberOf(String puid) {
        return jdbc.sql("select user_id from user_social_accounts where provider_user_id = :i").param("i", puid).query(Long.class).single();
    }

    static String kakaoId(String token) {
        return String.valueOf(idOf(token));
    }

    void socialLink(long userId, String provider, String puid, String email) {
        jdbc.sql("insert into user_social_accounts (user_id, provider, provider_user_id, email, created_at, updated_at) values (:u, :p, :i, :e, :n, :n)")
                .param("u", userId).param("p", provider).param("i", puid).param("e", email).param("n", seoul()).update();
    }

    Map<String, Object> kakao(String token, String extra, int status) throws Exception {
        return call("/api/social/kakao", kakaoBody(token, extra), null, status);
    }

    Map<String, Object> apple(String sub, String extra, int status) throws Exception {
        return call("/api/social/apple", appleLogin(sub, null, extra), null, status);
    }

    @Test
    void kakaoMemberIsFoundByVerifiedEmailOnAppleLogin() throws Exception {
        kakaoMail("t-mail-a", "Same.A@Example.com");
        kakao("t-mail-a", AG, 200);
        long id = memberOf(kakaoId("t-mail-a"));
        assertEquals("same.a@example.com", emailOf(kakaoId("t-mail-a")));
        appleMail("apple-e01", "same.a@example.com");
        Map<String, Object> d = data(apple("apple-e01", "", 200));
        assertEquals("signed_in", d.get("result"));
        assertEquals(true, d.get("auto_linked"));
        assertEquals(false, d.get("is_new"));
        assertNotNull(d.get("token"));
        assertEquals(id, memberOf("apple-e01"));
        assertEquals("same.a@example.com", emailOf("apple-e01"));
        assertEquals(false, data(apple("apple-e01", "", 200)).get("auto_linked"));
    }

    @Test
    void appleMemberIsFoundByVerifiedEmailOnKakaoLogin() throws Exception {
        appleClaims.put("apple-e02", Map.of("email", "b@example.com", "email_verified", true));
        apple("apple-e02", AG, 200);
        kakaoMail("t-mail-b", "b@example.com");
        Map<String, Object> d = data(kakao("t-mail-b", "", 200));
        assertEquals(true, d.get("auto_linked"));
        assertEquals(memberOf("apple-e02"), memberOf(kakaoId("t-mail-b")));
    }

    @Test
    void emailGoesThroughSignupTicketEncrypted() throws Exception {
        appleMail("apple-e03", "c@example.com");
        String ticket = (String) data(apple("apple-e03", "", 200)).get("signup_ticket");
        assertEquals(false, new String(java.util.Base64.getUrlDecoder().decode(ticket.split("\\.")[1]), StandardCharsets.UTF_8).contains("example.com"));
        call("/api/social/apple", "{\"signup_ticket\":\"" + ticket + "\"" + AG + "}", null, 200);
        assertEquals("c@example.com", emailOf("apple-e03"));
        kakaoMail("t-mail-c", "c@example.com");
        assertEquals(true, data(kakao("t-mail-c", "", 200)).get("auto_linked"));
    }

    @Test
    void ticketWithoutEmailOrKeyStillSignsUp() throws Exception {
        // 암호화 키가 없으면 티켓에 이메일을 싣지 않는다. 이메일을 싣지 않던 때의 티켓도 같은 모양이다
        String ticket = tickets.issue(new SocialIdentity("KAKAO", "9000999999", null, "테스트소셜", null, "d@example.com"), new SocialTokenCrypto(""));
        call("/api/social/kakao", "{\"signup_ticket\":\"" + ticket + "\"" + AG + "}", null, 200);
        assertNull(emailOf("9000999999"));
    }

    @Test
    void unverifiedOrHiddenEmailIsNeitherStoredNorUsed() throws Exception {
        appleMail("apple-e04", "e@example.com");
        apple("apple-e04", AG, 200);
        kakaoMail("t-mail-e1", "e@example.com", false, true);
        kakaoMail("t-mail-e2", "e@example.com", true, false);
        assertEquals("agree_required", data(kakao("t-mail-e1", "", 200)).get("result"));
        assertEquals("agree_required", data(kakao("t-mail-e2", "", 200)).get("result"));
        kakao("t-mail-e1", AG, 200);
        assertNull(emailOf(kakaoId("t-mail-e1")));

        kakaoMail("t-mail-f", "f@example.com");
        kakao("t-mail-f", AG, 200);
        appleClaims.put("apple-e05", Map.of("email", "f@example.com", "email_verified", "false"));
        appleClaims.put("apple-e06", Map.of("email", "f@example.com", "email_verified", true, "is_private_email", "true"));
        appleClaims.put("apple-e07", Map.of("email", "f@example.com"));
        for (String sub : List.of("apple-e05", "apple-e06", "apple-e07")) {
            assertEquals("agree_required", data(apple(sub, "", 200)).get("result"));
        }
        apple("apple-e06", AG, 200);
        assertNull(emailOf("apple-e06"));
    }

    @Test
    void emailDifferingOnlyInAccentDoesNotLink() throws Exception {
        long a = newUser("테스트소셜", null, false);
        socialLink(a, "KAKAO", "9000000001", "jose@example.com");
        appleMail("apple-e08", "jos\u00e9@example.com");
        assertEquals("agree_required", data(apple("apple-e08", "", 200)).get("result"));
    }

    @Test
    void twoCandidatesAreNotChosen() throws Exception {
        long a = newUser("테스트소셜", null, false);
        long b = newUser("테스트소셜", null, false);
        socialLink(a, "KAKAO", "9000000002", "g@example.com");
        socialLink(b, "KAKAO", "9000000003", "g@example.com");
        appleMail("apple-e09", "g@example.com");
        assertEquals("agree_required", data(apple("apple-e09", "", 200)).get("result"));
        Map<String, Object> d = data(apple("apple-e09", AG, 200));
        assertEquals(true, d.get("is_new"));
        assertEquals(false, d.get("auto_linked"));
        assertEquals(1, linkCount(a));
        assertEquals(1, linkCount(b));
    }

    @Test
    void memberWhoAlreadyHasTheProviderIsNotLinkedAgain() throws Exception {
        long a = newUser("테스트소셜", null, false);
        socialLink(a, "APPLE", "apple-e10", "h@example.com");
        appleMail("apple-e11", "h@example.com");
        assertEquals("agree_required", data(apple("apple-e11", "", 200)).get("result"));
        assertEquals(1, linkCount(a));
    }

    @Test
    void phoneAndEmailPointingAtDifferentMembersLinksNeither() throws Exception {
        long byPhone = newUser("테스트소셜", "01077770001", false);
        long byEmail = newUser("테스트소셜", null, false);
        socialLink(byEmail, "APPLE", "apple-e12", "i@example.com");
        kakaoAccounts.put("t-mail-phone", "{\"has_phone_number\":true,\"phone_number_needs_agreement\":false,\"phone_number\":\"+82 10-7777-0001\",\"email\":\"i@example.com\",\"is_email_valid\":true,\"is_email_verified\":true}");
        assertEquals("agree_required", data(kakao("t-mail-phone", "", 200)).get("result"));
        assertEquals("이미 가입된 휴대폰 번호입니다. 쓰던 방법으로 로그인한 뒤 연결해 주세요.", kakao("t-mail-phone", AG, 403).get("message"));
        assertEquals(1, userCount("contact = '01077770001'"));
        assertEquals(0, linkCount(byPhone));
        assertEquals(1, linkCount(byEmail));
        // 둘이 같은 회원이면 잇는다
        jdbc.sql("delete from user_social_accounts where user_id = :u").param("u", byEmail).update();
        socialLink(byPhone, "APPLE", "apple-e12", "i@example.com");
        Map<String, Object> d = data(kakao("t-mail-phone", "", 200));
        assertEquals(true, d.get("auto_linked"));
        assertEquals(byPhone, memberOf(kakaoId("t-mail-phone")));
    }

    @Test
    void suspendedIsRejectedAndWithdrawnGetsNoRestoreTicketByEmail() throws Exception {
        long suspended = newUser("테스트소셜", null, true);
        socialLink(suspended, "KAKAO", "9000000004", "j@example.com");
        appleMail("apple-e13", "j@example.com");
        assertEquals("이용이 정지된 계정입니다.", apple("apple-e13", AG, 403).get("message"));
        jdbc.sql("update users set deleted_at = :d where id = :i").param("d", seoul()).param("i", suspended).update();
        assertEquals("이용이 정지된 계정입니다.", apple("apple-e13", AG, 403).get("message"));
        assertEquals(1, linkCount(suspended));

        long gone = newUser("테스트소셜", null, false);
        socialLink(gone, "KAKAO", "9000000005", "k@example.com");
        jdbc.sql("update users set deleted_at = :d where id = :i").param("d", seoul()).param("i", gone).update();
        appleMail("apple-e14", "k@example.com");
        Map<String, Object> d = data(apple("apple-e14", "", 200));
        assertEquals("agree_required", d.get("result"));
        assertNull(d.get("restore_ticket"));
    }

    @Test
    void linkedLoginKeepsTheStoredEmailCurrent() throws Exception {
        kakaoMail("t-mail-l", "l@example.com");
        kakao("t-mail-l", AG, 200);
        kakaoMail("t-mail-l", "l@example.com", false, true);
        kakao("t-mail-l", "", 200);
        assertNull(emailOf(kakaoId("t-mail-l")));
        kakaoMail("t-mail-l", "l2@example.com");
        kakao("t-mail-l", "", 200);
        assertEquals("l2@example.com", emailOf(kakaoId("t-mail-l")));

        appleMail("apple-e15", "m@example.com");
        apple("apple-e15", AG, 200);
        appleClaims.remove("apple-e15");
        apple("apple-e15", "", 200);
        assertEquals("m@example.com", emailOf("apple-e15"));   // Apple 은 이메일이 없으면 그대로
        appleMail("apple-e15", "m2@example.com");
        apple("apple-e15", "", 200);
        assertEquals("m2@example.com", emailOf("apple-e15"));
    }

    @Test
    void explicitLinkStoresTheEmail() throws Exception {
        long a = newUser("테스트소셜", null, false);
        appleMail("apple-e16", "n@example.com");
        call("/api/social/apple/link", appleLogin("apple-e16", null, ""), bearer(a), 200);
        assertEquals("n@example.com", emailOf("apple-e16"));
    }

    @Test
    void unlinkedProviderIsNotLinkedAgainByEmail() throws Exception {
        kakaoMail("t-mail-u", "u@example.com");
        kakao("t-mail-u", AG, 200);
        long id = memberOf(kakaoId("t-mail-u"));
        appleMail("apple-e17", "u@example.com");
        apple("apple-e17", "", 200);
        deleteLink(id, "kakao").andExpect(status().isOk());
        apple("apple-e17", "", 200);   // 남은 방법으로 로그인해도 표시는 그대로
        assertEquals("", emailOf("apple-e17"));
        assertEquals("agree_required", data(kakao("t-mail-u", "", 200)).get("result"));
        assertEquals(1, linkCount(id));
    }

    @Test
    void unlinkIsRememberedAfterEveryLinkIsGone() throws Exception {
        kakaoMail("t-mail-all", "all@example.com");
        kakao("t-mail-all", AG, 200);
        long id = memberOf(kakaoId("t-mail-all"));
        jdbc.sql("update users set contact = '01077770009' where id = :id").param("id", id).update();
        deleteLink(id, "kakao").andExpect(status().isOk());
        assertEquals(0, linkCount(id));
        appleMail("apple-e20", "all@example.com");
        call("/api/social/apple/link", appleLogin("apple-e20", null, ""), bearer(id), 200);
        assertEquals("all@example.com", emailOf("apple-e20"));
        assertEquals("agree_required", data(kakao("t-mail-all", "", 200)).get("result"));
        assertEquals(1, linkCount(id));
    }

    @Test
    void withdrawnLoginUpdatesTheStoredEmailButNotTheToken() throws Exception {
        appleMail("apple-e21", "w@example.com");
        apple("apple-e21", AG, 200);
        jdbc.sql("update users set deleted_at = '" + seoul() + "' where id = :id").param("id", memberOf("apple-e21")).update();
        String token = storedToken("apple-e21");
        appleClaims.put("apple-e21", Map.of("email", "y@privaterelay.appleid.com", "email_verified", "true", "is_private_email", "true"));
        assertEquals("withdrawn", data(apple("apple-e21", "", 200)).get("result"));
        assertNull(emailOf("apple-e21"));
        assertEquals(token, storedToken("apple-e21"));
    }

    @Test
    void appleHidingTheEmailLaterClearsTheStoredOne() throws Exception {
        appleMail("apple-e19", "h@example.com");
        apple("apple-e19", AG, 200);
        assertEquals("h@example.com", emailOf("apple-e19"));
        appleClaims.put("apple-e19", Map.of("email", "x@privaterelay.appleid.com", "email_verified", "true", "is_private_email", "true"));
        apple("apple-e19", "", 200);
        assertNull(emailOf("apple-e19"));
    }

    @Test
    void sameEmailWithAnotherPhoneFromProviderIsNotLinked() throws Exception {
        appleMail("apple-e18", "o@example.com");
        apple("apple-e18", AG, 200);
        long id = memberOf("apple-e18");
        jdbc.sql("update users set contact = '01077770002' where id = :id").param("id", id).update();
        kakaoAccounts.put("t-mail-other", "{\"has_phone_number\":true,\"phone_number_needs_agreement\":false,\"phone_number\":\"+82 10-7777-0003\",\"email\":\"o@example.com\",\"is_email_valid\":true,\"is_email_verified\":true}");
        assertEquals("agree_required", data(kakao("t-mail-other", "", 200)).get("result"));
        assertEquals(1, linkCount(id));
    }

    // ---- 탈퇴 계정의 Apple 토큰, 정지 해제

    @Test
    void appleLoginOnWithdrawnMemberRevokesTheNewTokenInsteadOfStoringIt() throws Exception {
        apple("apple-h01", AG, 200);
        long id = memberOf("apple-h01");
        withdraw(id, 200);
        revoked.clear();
        String body = appleLogin("apple-h01", null, "");
        assertEquals("withdrawn", data(call("/api/social/apple", body, null, 200)).get("result"));
        assertEquals("rt-" + codeOf(body), revoked.get(0).get("token"));
        assertNull(storedToken("apple-h01"));
    }

    @Test
    void appleLoginOnWithdrawnTrainerRevokesTheNewTokenAndKeepsItOutOfTheTicket() throws Exception {
        long gone = newTrainer(3, false);
        trainerLink(gone, "APPLE", "apple-h02", null);
        String body = appleLogin("apple-h02", null, "");
        String ticket = ticketOf(call("/api/trainer/social/apple", body, null, 200));
        assertEquals("rt-" + codeOf(body), revoked.get(0).get("token"));
        assertNull(trainerToken("APPLE", "apple-h02"));
        assertNull(tickets.readFor(ticket, "trainer_social_link").getClaim("rt"));
    }

    @Test
    void tokenKeptForTheOtherSideIsHandedOverSoTheLastSideCanRevokeIt() throws Exception {
        String body = appleLogin("apple-h03", null, AG);
        call("/api/social/apple", body, null, 200);
        long member = memberOf("apple-h03");
        long trainer = newTrainer(-1, false);
        trainerLink(trainer, "APPLE", "apple-h03", null);
        withdraw(member, 200);
        assertEquals(0, revoked.size());
        assertEquals(storedToken("apple-h03"), trainerToken("APPLE", "apple-h03"));
        jdbc.sql("delete from user_social_accounts where provider_user_id = 'apple-h03'").update();   // 개인정보 삭제
        withdrawTrainer(trainer);
        assertEquals("rt-" + codeOf(body), revoked.get(0).get("token"));
    }

    @Test
    void sameEmailOnTwoMembersIsNotLinkedEvenWhenOneHasUnlinked() throws Exception {
        kakaoMail("t-mail-two-a", "two@example.com");
        kakao("t-mail-two-a", AG, 200);
        long first = memberOf(kakaoId("t-mail-two-a"));
        appleMail("apple-e22", "other@example.com");
        apple("apple-e22", AG, 200);
        jdbc.sql("update user_social_accounts set email = 'two@example.com' where provider_user_id = 'apple-e22'").update();
        jdbc.sql("insert into user_social_unlinks (user_id, created_at) values (:u, :n)").param("u", first).param("n", seoul()).update();
        kakaoMail("t-mail-two-c", "two@example.com");
        assertEquals("agree_required", data(kakao("t-mail-two-c", "", 200)).get("result"));
    }

    @Test
    void suspensionCoversEveryAccountWithTheSameContact() throws Exception {
        long withdrawn = newUser("테스트소셜", "01077770011", false);
        jdbc.sql("update users set deleted_at = :d where id = :i").param("d", seoul()).param("i", withdrawn).update();
        long active = newUser("테스트소셜", "01077770011", false);
        jdbc.sql("insert into admins (email, name, password, role, created_at, updated_at) values ('social-test@t.kr', 'x', 'x', 'GENERAL', :n, :n)").param("n", seoul()).update();
        long admin = jdbc.sql("select id from admins where email = 'social-test@t.kr'").query(Long.class).single();
        try {
            for (boolean suspend : new boolean[] {true, false}) {
                mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch("/api/admin/users/" + active + "/suspension").contentType("application/json").content("{\"is_suspended\":" + suspend + "}")
                        .header("Authorization", "Bearer " + jwt.issue(AccountType.ADMIN, admin, "http://x/")).header("X-Real-IP", "10.9.9." + ip.getAndIncrement())).andExpect(status().isOk());
                assertEquals(suspend ? 2 : 0, userCount("id in (" + withdrawn + "," + active + ") and suspended_at is not null"));
            }
        } finally {
            jdbc.sql("delete from admins where id = :i").param("i", admin).update();
        }
    }

    @Test
    void liftingSuspensionOnAnErasedMemberWithoutContactRemovesTheKeptLinks() throws Exception {
        long id = newUser("테스트소셜", null, true);
        jdbc.sql("update users set deleted_at = :d, personal_info_erased_at = :d where id = :i").param("d", seoul()).param("i", id).update();
        socialLink(id, "KAKAO", "9000000006", "o@example.com");
        jdbc.sql("insert into admins (email, name, password, role, created_at, updated_at) values ('social-test@t.kr', 'x', 'x', 'GENERAL', :n, :n)").param("n", seoul()).update();
        long admin = jdbc.sql("select id from admins where email = 'social-test@t.kr'").query(Long.class).single();
        try {
            mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch("/api/admin/users/" + id + "/suspension").contentType("application/json").content("{\"is_suspended\":false}")
                    .header("Authorization", "Bearer " + jwt.issue(AccountType.ADMIN, admin, "http://x/")).header("X-Real-IP", "10.9.9." + ip.getAndIncrement())).andExpect(status().isOk());
            assertEquals(0, linkCount(id));
            assertEquals(0, userCount("id = " + id + " and suspended_at is not null"));
        } finally {
            jdbc.sql("delete from admins where id = :i").param("i", admin).update();
        }
    }
}
