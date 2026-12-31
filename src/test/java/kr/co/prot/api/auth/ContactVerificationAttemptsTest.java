package kr.co.prot.api.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;

/** 인증번호 확인은 5번까지이고, 맞게 넣은 것은 횟수에 넣지 않는다 (PHP VerificationsTest 와 같은 규칙) */
@SpringBootTest(properties = "prot.environment=local")
@AutoConfigureMockMvc
class ContactVerificationAttemptsTest {

    static final String CONTACT = "01099990123";

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;

    @BeforeEach
    @AfterEach
    void clean() {
        jdbc.sql("delete from contact_verifications where contact = :c").param("c", CONTACT).update();
    }

    private MockHttpServletResponse send(String path, String body) throws Exception {
        return mvc.perform(post(path).header("X-Real-IP", "10.77.0.1").contentType("application/json").content(body)).andReturn().getResponse();
    }

    private MockHttpServletResponse verify(String code) throws Exception {
        return send("/api/contact-verifications/verify", "{\"contact\":\"" + CONTACT + "\",\"code\":\"" + code + "\"}");
    }

    private int attempts() {
        return jdbc.sql("select attempts from contact_verifications where contact = :c and account_type = 'user'").param("c", CONTACT).query(Integer.class).single();
    }

    @Test
    void wrongCodesStopAtFiveAndRightCodeIsNotCounted() throws Exception {
        assertEquals(200, send("/api/contact-verifications", "{\"contact\":\"" + CONTACT + "\"}").getStatus());
        for (int i = 0; i < 4; i++) {
            assertEquals(403, verify("000000").getStatus());
        }
        assertEquals(200, verify("123456").getStatus());
        assertEquals(4, attempts());
        assertEquals(403, verify("000000").getStatus());
        assertEquals(5, attempts());
        MockHttpServletResponse over = verify("123456");
        assertEquals(403, over.getStatus());
        assertTrue(over.getContentAsString(StandardCharsets.UTF_8).contains("입력 횟수를 초과했습니다"));
        assertEquals(5, attempts());
    }

    @Test
    void verificationIsUsableOnlyWithItsToken() throws Exception {
        assertEquals(200, send("/api/contact-verifications", "{\"contact\":\"" + CONTACT + "\"}").getStatus());
        String response = verify("123456").getContentAsString(StandardCharsets.UTF_8);
        String token = response.replaceAll(".*\"verification_token\":\"([^\"]+)\".*", "$1");
        String body = "{\"contact\":\"" + CONTACT + "\"}";

        assertEquals(403, send("/api/sign-in", body).getStatus());
        MockHttpServletResponse signedIn = mvc.perform(post("/api/sign-in").header("X-Real-IP", "10.77.0.1").header("X-Verification-Token", token)
                .contentType("application/json").content(body)).andReturn().getResponse();
        assertEquals(200, signedIn.getStatus(), signedIn.getContentAsString(StandardCharsets.UTF_8));
    }
}
