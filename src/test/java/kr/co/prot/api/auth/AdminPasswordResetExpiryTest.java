package kr.co.prot.api.auth;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import kr.co.prot.api.common.Mailer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;

/** 인증번호 유효 시간이 지나면 맞는 번호도 안 된다 (유효 시간을 0분으로 줄여 시험) */
@SpringBootTest(properties = "prot.admin-reset.code-minutes=0")
@AutoConfigureMockMvc
@Import(AdminPasswordResetExpiryTest.FakeMail.class)
class AdminPasswordResetExpiryTest {

    static final LinkedBlockingQueue<String[]> SENT = new LinkedBlockingQueue<>();

    @TestConfiguration
    static class FakeMail {
        @Bean
        @Primary
        Mailer fakeMailer() {
            return (to, subject, html) -> SENT.add(new String[] {to, subject, html});
        }
    }

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    String email = "expire" + System.nanoTime() % 100000000L + "@t.kr";

    @AfterEach
    void clean() {
        jdbc.sql("delete from admins where email = :e").param("e", email).update();
    }

    @Test
    void expiredCodeIsRefused() throws Exception {
        jdbc.sql("insert into admins (email, password, name, role, created_at, updated_at) values (:e, 'x', '만료', 'GENERAL', now(), now())").param("e", email).update();
        mvc.perform(post("/api/admin/password-reset/code").contentType(MediaType.APPLICATION_JSON).header("X-Real-IP", "10.78.1.1").content("{\"email\":\"" + email + "\"}")).andExpect(status().isOk());
        String[] m = SENT.poll(5, TimeUnit.SECONDS);
        assertNotNull(m);
        mvc.perform(post("/api/admin/password-reset").contentType(MediaType.APPLICATION_JSON).header("X-Real-IP", "10.78.1.2")
                        .content("{\"email\":\"" + email + "\",\"code\":\"" + m[2].replaceAll("\\D", "") + "\",\"password\":\"Newpass12!\",\"password_confirmation\":\"Newpass12!\"}"))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.message").value("인증번호가 맞지 않거나 만료됐습니다."));
    }
}
