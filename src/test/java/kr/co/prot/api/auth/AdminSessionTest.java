package kr.co.prot.api.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.time.Instant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;

/** 관리자 토큰은 발급 12시간 뒤에는 exp 가 남아도 막고, 갱신할 수 없다 */
@SpringBootTest
@AutoConfigureMockMvc
class AdminSessionTest {

    static final String EMAIL = "session@admin-test.kr";

    @Autowired MockMvc mvc;
    @Autowired JwtIssuer jwt;
    @Autowired JdbcClient jdbc;

    @AfterEach
    void clean() {
        jdbc.sql("delete from admins where email = :e").param("e", EMAIL).update();
    }

    @Test
    void endsTwelveHoursAfterIssue() throws Exception {
        jdbc.sql("insert into admins (name, email, password, role) values ('시험', :e, 'x', 'SUPER')").param("e", EMAIL).update();
        long id = jdbc.sql("select id from admins where email = :e").param("e", EMAIL).query(Long.class).single();
        long now = Instant.now().getEpochSecond();

        assertEquals(200, status(jwt.issue(AccountType.ADMIN, id, "http://x/", now - 11 * 3600, 43200)));
        assertEquals(401, status(jwt.issue(AccountType.ADMIN, id, "http://x/", now - 13 * 3600, 43200)));

        String fresh = "Bearer " + jwt.issue(AccountType.ADMIN, id, "http://x/", 720);
        int renewed = mvc.perform(post("/api/renew-token").header("Authorization", fresh).header("X-Real-IP", "10.7.6.9")).andReturn().getResponse().getStatus();
        assertEquals(401, renewed);
    }

    private int status(String token) throws Exception {
        return mvc.perform(get("/api/admin/admins/me").header("Authorization", "Bearer " + token).header("X-Real-IP", "10.7.6.8"))
                .andReturn().getResponse().getStatus();
    }
}
