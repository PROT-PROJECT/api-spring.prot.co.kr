package kr.co.prot.api.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;

/** PROT_ENVIRONMENT 를 정하지 않으면 인증번호는 매번 새로 만든다 (속성을 지정하지 않고 띄운다) */
// 실행하는 셸의 PROT_ENVIRONMENT 와 상관없이 값이 없는 상태로 본다
@SpringBootTest(properties = "prot.environment=")
@AutoConfigureMockMvc
class VerificationCodeEnvironmentTest {

    static final List<String> CONTACTS = List.of("01099990201", "01099990202", "01099990203");

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;

    @BeforeEach
    @AfterEach
    void clean() {
        jdbc.sql("delete from contact_verifications where contact in (:c)").param("c", CONTACTS).update();
    }

    @Test
    void codeIsRandomWhenEnvironmentIsNotSet() throws Exception {
        Set<String> codes = new HashSet<>();
        for (String contact : CONTACTS) {
            var res = mvc.perform(post("/api/contact-verifications").header("X-Real-IP", "10.77.0.9").contentType("application/json")
                    .content("{\"contact\":\"" + contact + "\"}")).andReturn().getResponse();
            assertEquals(200, res.getStatus());
            codes.add(jdbc.sql("select code from contact_verifications where contact = :c").param("c", contact).query(String.class).single());
        }
        assertTrue(codes.size() > 1);
    }
}
