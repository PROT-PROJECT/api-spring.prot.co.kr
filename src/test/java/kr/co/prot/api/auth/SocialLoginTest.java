package kr.co.prot.api.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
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
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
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
    static HttpServer kakao;
    static HttpServer keys;
    static RSAKey signing;
    static RSAKey other;
    static final AtomicInteger ip = new AtomicInteger(1);

    static {
        try {
            signing = new RSAKeyGenerator(2048).keyID("k1").generate();
            other = new RSAKeyGenerator(2048).keyID("k1").generate();
            kakao = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            kakao.createContext("/", ex -> {
                String auth = ex.getRequestHeaders().getFirst("Authorization");
                String t = auth == null ? "" : auth.replace("Bearer ", "");
                String path = ex.getRequestURI().getPath();
                int code = 200;
                String body;
                if (t.equals("t-expired")) {
                    code = 401;
                    body = "{\"code\":-401}";
                } else if (t.equals("t-error")) {
                    code = 500;
                    body = "{}";
                } else if (path.equals("/v1/user/access_token_info")) {
                    body = "{\"id\":" + idOf(t) + ",\"app_id\":" + (t.equals("t-otherapp") ? "999" : APP_ID) + "}";
                } else {
                    String acc = t.startsWith("t-phone") ? "{\"has_phone_number\":true,\"phone_number_needs_agreement\":false,\"phone_number\":\"+82 10-" + (t.equals("t-phone-existing") ? "7777-0001" : "7777-0002") + "\",\"profile\":{\"nickname\":\"카카오닉\"}}"
                            : "{\"has_phone_number\":false,\"profile\":{\"nickname\":\"번호없음\"}}";
                    body = "{\"id\":" + idOf(t) + ",\"kakao_account\":" + acc + "}";
                }
                byte[] b = body.getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().add("Content-Type", "application/json");
                ex.sendResponseHeaders(code, b.length);
                ex.getResponseBody().write(b);
                ex.close();
            });
            kakao.start();
            keys = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            keys.createContext("/keys", ex -> {
                byte[] b = new JWKSet(signing.toPublicJWK()).toString().getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(200, b.length);
                ex.getResponseBody().write(b);
                ex.close();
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
        r.add("prot.kakao.api-base", () -> "http://127.0.0.1:" + kakao.getAddress().getPort());
        r.add("prot.kakao.app-id", () -> APP_ID);
        r.add("prot.apple.keys-url", () -> "http://127.0.0.1:" + keys.getAddress().getPort() + "/keys");
        r.add("prot.apple.client-id", () -> AUD);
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

    @Test
    void kakaoNoPhoneCreatesNumberlessAccountThenLogsIn() throws Exception {
        Map<String, Object> first = data(call("/api/social/kakao", "{\"access_token\":\"t-nophone\",\"agrees\":{\"age\":true,\"terms\":true,\"privacy\":true}}", null, 200));
        assertEquals(true, first.get("is_new"));
        assertEquals(true, first.get("needs_contact"));
        assertNotNull(first.get("token"));
        assertEquals(1, userCount("name = '번호없음' and contact is null"));
        Map<String, Object> second = data(call("/api/social/kakao", "{\"access_token\":\"t-nophone\"}", null, 200));
        assertEquals(false, second.get("is_new"));
        assertEquals(1, userCount("name = '번호없음'"));
    }

    @Test
    void kakaoPhoneCreatesAccountWithVerifiedNumber() throws Exception {
        Map<String, Object> d = data(call("/api/social/kakao", "{\"access_token\":\"t-phone-new\",\"agrees\":{\"age\":true,\"terms\":true,\"privacy\":true}}", null, 200));
        assertEquals(true, d.get("is_new"));
        assertEquals(false, d.get("needs_contact"));
        assertEquals(1, userCount("contact = '01077770002'"));
    }

    @Test
    void kakaoPhoneLinksToExistingMemberWithSameNumber() throws Exception {
        long id = newUser("테스트소셜", "01077770001", false);
        Map<String, Object> d = data(call("/api/social/kakao", "{\"access_token\":\"t-phone-existing\"}", null, 200));
        assertEquals(false, d.get("is_new"));
        assertEquals(1, userCount("contact = '01077770001'"));
        assertEquals(id, jdbc.sql("select user_id from user_social_accounts where provider = 'KAKAO'").query(Long.class).single());
    }

    @Test
    @SuppressWarnings("unchecked")
    void newAccountNeedsAgreements() throws Exception {
        Map<String, Object> m = data(call("/api/social/kakao", "{\"access_token\":\"t-nophone\"}", null, 200));
        assertEquals("agree_required", m.get("result"));
        assertNull(m.get("token"));
        assertEquals(0, userCount("name = '번호없음'"));
        call("/api/social/kakao", "{\"access_token\":\"t-nophone\",\"agrees\":{\"age\":true,\"terms\":true,\"privacy\":false}}", null, 422);
        assertEquals(0, userCount("name = '번호없음'"));
        Map<String, Object> ok = data(call("/api/social/kakao", "{\"access_token\":\"t-nophone\",\"agrees\":{\"age\":true,\"terms\":true,\"privacy\":true}}", null, 200));
        assertEquals(true, ok.get("is_new"));
        assertEquals(1, jdbc.sql("select count(*) from users where name = '번호없음' and terms_agreed_at is not null").query(Long.class).single());
        assertEquals(1, jdbc.sql("select count(*) from consent_records where document = 'USER_TERMS' and account_type = 'user' and account_id = (select id from users where name = '번호없음')").query(Long.class).single());
        // 이미 연결된 계정은 동의 없이도 로그인
        assertEquals(false, data(call("/api/social/kakao", "{\"access_token\":\"t-nophone\"}", null, 200)).get("is_new"));
        // 번호로 기존 회원에 연결되는 경우도 동의 없이 된다
        newUser("테스트소셜", "01077770001", false);
        assertEquals(false, data(call("/api/social/kakao", "{\"access_token\":\"t-phone-existing\"}", null, 200)).get("is_new"));
    }

    @Test
    void kakaoRejectsBadTokens() throws Exception {
        call("/api/social/kakao", "{\"access_token\":\"t-otherapp\"}", null, 403);
        call("/api/social/kakao", "{\"access_token\":\"t-expired\"}", null, 403);
        call("/api/social/kakao", "{\"access_token\":\"t-error\"}", null, 503);
        call("/api/social/kakao", "{}", null, 422);
        call("/api/social/kakao", "{\"access_token\":[1]}", null, 422);
        assertEquals(0, userCount("name = '번호없음'"));
    }

    @Test
    void suspendedLinkedAccountIsRejected() throws Exception {
        call("/api/social/kakao", "{\"access_token\":\"t-nophone\",\"agrees\":{\"age\":true,\"terms\":true,\"privacy\":true}}", null, 200);
        jdbc.sql("update users set suspended_at = now() where name = '번호없음'").update();
        Map<String, Object> m = call("/api/social/kakao", "{\"access_token\":\"t-nophone\"}", null, 403);
        assertEquals("이용이 정지된 계정입니다.", m.get("message"));
    }

    @Test
    void appleVerifiesSignatureAudienceIssuerExpiryAndNonce() throws Exception {
        long future = System.currentTimeMillis() + 600_000;
        String iss = "https://appleid.apple.com";
        Map<String, Object> ok = data(call("/api/social/apple", "{\"identity_token\":\"" + appleToken(signing, AUD, iss, future, "n1", "apple-001") + "\",\"nonce\":\"n1\",\"agrees\":{\"age\":true,\"terms\":true,\"privacy\":true}}", null, 200));
        assertEquals(true, ok.get("is_new"));
        assertEquals(true, ok.get("needs_contact"));
        Map<String, Object> again = data(call("/api/social/apple", "{\"identity_token\":\"" + appleToken(signing, AUD, iss, future, null, "apple-001") + "\"}", null, 200));
        assertEquals(false, again.get("is_new"));
        call("/api/social/apple", "{\"identity_token\":\"" + appleToken(other, AUD, iss, future, null, "apple-002") + "\"}", null, 403);
        call("/api/social/apple", "{\"identity_token\":\"" + appleToken(signing, "kr.other", iss, future, null, "apple-003") + "\"}", null, 403);
        call("/api/social/apple", "{\"identity_token\":\"" + appleToken(signing, AUD, "https://evil.example", future, null, "apple-004") + "\"}", null, 403);
        call("/api/social/apple", "{\"identity_token\":\"" + appleToken(signing, AUD, iss, System.currentTimeMillis() - 600_000, null, "apple-005") + "\"}", null, 403);
        call("/api/social/apple", "{\"identity_token\":\"" + appleToken(signing, AUD, iss, future, "other", "apple-006") + "\",\"nonce\":\"n1\"}", null, 403);
        call("/api/social/apple", "{\"identity_token\":\"not.a.jwt\"}", null, 403);
        Map<String, Object> needs = data(call("/api/social/apple", "{\"identity_token\":\"" + appleToken(signing, AUD, iss, future, null, "apple-007") + "\"}", null, 200));
        assertEquals("agree_required", needs.get("result"));
        assertEquals(0, jdbc.sql("select count(*) from user_social_accounts where provider_user_id in ('apple-002','apple-003','apple-004','apple-005','apple-006')").query(Long.class).single());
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
        call("/api/social/kakao/link", "{\"access_token\":\"t-nophone\"}", ta, 200);
        call("/api/social/kakao/link", "{\"access_token\":\"t-nophone\"}", ta, 200);   // 같은 계정이면 그대로
        call("/api/social/kakao/link", "{\"access_token\":\"t-nophone\"}", tb, 403);   // 다른 계정이 가졌다
        call("/api/social/kakao/link", "{\"access_token\":\"t-phone-new\"}", ta, 403);   // 이 계정엔 이미 다른 카카오가 있다
        call("/api/social/kakao/link", "{\"access_token\":\"t-nophone\"}", null, 401);
    }
}
