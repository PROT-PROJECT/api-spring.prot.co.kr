package kr.co.prot.api.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.ZoneId;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;

/** 번호 가입의 선택 위치기반서비스 동의: 고른 때만 시각과 동의 기록을 남긴다 (PHP AuthController::signUp 과 같게) */
@SpringBootTest
@AutoConfigureMockMvc
class UserSignUpLocationTest {

    private static final String CONTACTS = "0108889%";

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;

    @AfterEach
    void clean() {
        jdbc.sql("delete from consent_records where account_type = 'user' and account_id in (select id from users where contact like '" + CONTACTS + "')").update();
        jdbc.sql("delete from users where contact like '" + CONTACTS + "'").update();
        jdbc.sql("delete from contact_verifications where contact like '" + CONTACTS + "'").update();
    }

    private void signUp(String contact, String extraAgrees, int expected) throws Exception {
        String now = LocalDateTime.now(ZoneId.of("Asia/Seoul")).withNano(0).toString().replace('T', ' ');
        jdbc.sql("insert into contact_verifications (contact, account_type, code, verified_at, created_at, updated_at) values (:c, 'user', '1', :n, :n, :n)").param("c", contact).param("n", now).update();
        String body = "{\"name\":\"김회원\",\"contact\":\"" + contact + "\",\"agrees\":{\"age\":1,\"terms\":1,\"privacy\":1" + extraAgrees + "}}";
        mvc.perform(post("/api/sign-up").contentType("application/json").content(body.getBytes(StandardCharsets.UTF_8)).header("X-Real-IP", "10.7.9." + contact.substring(10)))
                .andExpect(status().is(expected));
    }

    private long count(String sql, String contact) {
        return jdbc.sql(sql).param("c", contact).query(Long.class).single();
    }

    @Test
    void recordsOnlyWhenChosen() throws Exception {
        signUp("01088890001", ",\"location\":1", 200);
        signUp("01088890002", ",\"location\":0", 200);
        signUp("01088890003", "", 200);
        signUp("01088890004", ",\"location\":\"yes\"", 422);

        String agreed = "select count(*) from users where contact = :c and location_agreed_at is not null";
        String records = "select count(*) from consent_records where account_type = 'user' and document = 'LOCATION_TERMS' and account_id = (select id from users where contact = :c)";
        assertEquals(1, count(agreed, "01088890001"));
        assertEquals(1, count(records, "01088890001"));
        for (String contact : new String[] {"01088890002", "01088890003"}) {
            assertEquals(0, count(agreed, contact));
            assertEquals(0, count(records, contact));
        }
    }
}
