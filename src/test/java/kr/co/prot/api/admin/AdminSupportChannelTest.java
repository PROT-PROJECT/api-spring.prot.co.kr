package kr.co.prot.api.admin;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import kr.co.prot.api.auth.AccountType;
import kr.co.prot.api.auth.JwtIssuer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;

/** 본사 고객센터 채널 설정. 최고, 일반 관리자만 읽고 쓴다 */
@SpringBootTest
@AutoConfigureMockMvc
class AdminSupportChannelTest {

    static final String TAG = "support-test";

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @Autowired JwtIssuer jwt;

    String token(String role) {
        jdbc.sql("insert into admins (email, name, password, role) values (:e, :n, 'x', :r)")
                .param("e", TAG + System.nanoTime() + "@t.kr").param("n", TAG).param("r", role).update();
        long id = jdbc.sql("select last_insert_id()").query(Long.class).single();
        return "Bearer " + jwt.issue(AccountType.ADMIN, id, "http://x/");
    }

    @AfterEach
    void clean() {
        jdbc.sql("delete from support_channels").update();
        jdbc.sql("delete from admins where name = :n").param("n", TAG).update();
        jdbc.sql("delete from users where name = :n").param("n", TAG).update();
        jdbc.sql("delete from trainers where name = :n").param("n", TAG).update();
    }

    String appToken(AccountType type, String insert) {
        jdbc.sql(insert).param("n", TAG).update();
        return "Bearer " + jwt.issue(type, jdbc.sql("select last_insert_id()").query(Long.class).single(), "http://x/");
    }

    @Test
    void 저장한_설정을_다시_읽고_잘못된_값과_권한_없는_관리자는_막는다() throws Exception {
        String general = token("GENERAL");
        String url = "/api/admin/support-channels";
        mvc.perform(get(url).header("Authorization", general)).andExpect(status().isOk()).andExpect(jsonPath("$.data").isEmpty());

        String body = "{\"inquiry_enabled\":1,\"phone_enabled\":0,\"email_enabled\":true,\"department\":\"CENTER_SUPPORT\"}";
        mvc.perform(put(url).header("Authorization", general).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.inquiry_enabled").value(1)).andExpect(jsonPath("$.data.phone_enabled").value(0)).andExpect(jsonPath("$.data.email_enabled").value(1));
        mvc.perform(put(url).header("Authorization", general).contentType(MediaType.APPLICATION_JSON).content(body.replace("\"phone_enabled\":0", "\"phone_enabled\":1")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.phone_enabled").value(1));

        mvc.perform(put(url).header("Authorization", general).contentType(MediaType.APPLICATION_JSON).content(body.replace("CENTER_SUPPORT", "ELSEWHERE")))
                .andExpect(status().isUnprocessableEntity());
        mvc.perform(get(url).header("Authorization", token("SETTLEMENT"))).andExpect(status().isForbidden());

        // 회원앱, 트레이너앱은 저장한 전화·이메일만 받고, 저장한 적이 없으면 null 이다
        String member = appToken(AccountType.USER, "insert into users (name, contact) values (:n, '01099997777')");
        String trainer = appToken(AccountType.TRAINER, "insert into trainers (name, contact, trainer_code) values (:n, '01099996666', 'Y9777')");
        mvc.perform(get("/api/support-channels").header("Authorization", member))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.phone_enabled").value(1)).andExpect(jsonPath("$.data.email_enabled").value(1)).andExpect(jsonPath("$.data.inquiry_enabled").doesNotExist());
        mvc.perform(get("/api/trainer/support-channels").header("Authorization", trainer)).andExpect(status().isOk()).andExpect(jsonPath("$.data.phone_enabled").value(1));
        jdbc.sql("delete from support_channels").update();
        mvc.perform(get("/api/support-channels").header("Authorization", member)).andExpect(status().isOk()).andExpect(jsonPath("$.data").isEmpty());
    }
}
