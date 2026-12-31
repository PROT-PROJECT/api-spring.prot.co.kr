package kr.co.prot.api.owner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.nio.charset.StandardCharsets;
import kr.co.prot.api.auth.AccountType;
import kr.co.prot.api.auth.JwtIssuer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;

/** 트레이너 초대 코드는 7일 동안만 받는다. 복사할 때 부르던 경로는 늘리지 않고, 새 코드를 발급해야 다시 받는다 */
@SpringBootTest
@AutoConfigureMockMvc
class TrainerInviteExpiryTest {

    static final String TAG = "invite-test";
    static final String CODE = "QZ7D1";

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @Autowired JwtIssuer jwt;

    long owner, center, trainer;

    long insert(String sql) {
        jdbc.sql(sql).update();
        return jdbc.sql("select last_insert_id()").query(Long.class).single();
    }

    @BeforeEach
    void seed() {
        owner = insert("insert into owners (name, contact, email, password) values ('" + TAG + "', '01000006701', '" + TAG + "@x.kr', 'x')");
        center = insert("insert into centers (owner_id, name, code, business_number, address, created_at) values (" + owner + ", '" + TAG + "', '" + CODE + "', '3333333333', '서울', now() - interval 8 day)");
        jdbc.sql("insert into center_subscriptions (center_id, customer_key, is_exempt, status) values (:c, :k, 1, 'PENDING')").param("c", center).param("k", TAG + System.nanoTime()).update();
        jdbc.sql("update owners set center_id = :c where id = :o").param("c", center).param("o", owner).update();
        trainer = insert("insert into trainers (name, contact, trainer_code) values ('" + TAG + "', '01000006702', 'QZ7T1')");
    }

    @AfterEach
    void clean() {
        jdbc.sql("update owners set center_id = null where id = :o").param("o", owner).update();
        jdbc.sql("update trainers set center_id = null where id = :t").param("t", trainer).update();
        for (String table : new String[] {"consent_records", "center_trainers", "center_subscriptions"}) {
            jdbc.sql("delete from " + table + " where center_id = :c").param("c", center).update();
        }
        jdbc.sql("delete from centers where id = :c").param("c", center).update();
        jdbc.sql("delete from trainers where id = :t").param("t", trainer).update();
        jdbc.sql("delete from owners where id = :o").param("o", owner).update();
    }

    MockHttpServletResponse join() throws Exception {
        return join(CODE);
    }

    MockHttpServletResponse join(String code) throws Exception {
        return mvc.perform(post("/api/trainer/center-trainers").contentType("application/json").content("{\"code\":\"" + code + "\",\"agrees\":{\"third_party\":true}}")
                .header("Authorization", "Bearer " + jwt.issue(AccountType.TRAINER, trainer, "http://x/")).header("X-Real-IP", "10.6.7.1")).andReturn().getResponse();
    }

    @Test
    void expiredInviteWorksAgainOnlyWithANewCode() throws Exception {
        MockHttpServletResponse expired = join();
        assertEquals(403, expired.getStatus());
        assertTrue(expired.getContentAsString(StandardCharsets.UTF_8).contains("초대 코드가 만료됐어요"), expired.getContentAsString(StandardCharsets.UTF_8));

        MockHttpServletResponse renewed = mvc.perform(post("/api/owner/center/trainer-invite")
                .header("Authorization", "Bearer " + jwt.issue(AccountType.OWNER, owner, "http://x/")).header("X-Real-IP", "10.6.7.2")).andReturn().getResponse();
        assertEquals(200, renewed.getStatus(), renewed.getContentAsString(StandardCharsets.UTF_8));
        assertEquals(403, join().getStatus());

        MockHttpServletResponse issued = mvc.perform(post("/api/owner/center/trainer-invite-code")
                .header("Authorization", "Bearer " + jwt.issue(AccountType.OWNER, owner, "http://x/")).header("X-Real-IP", "10.6.7.3")).andReturn().getResponse();
        assertEquals(200, issued.getStatus(), issued.getContentAsString(StandardCharsets.UTF_8));
        String code = issued.getContentAsString(StandardCharsets.UTF_8).replaceAll("(?s).*\"code\":\"([A-Z0-9]{5})\".*", "$1");

        MockHttpServletResponse joined = join(code);
        assertEquals(200, joined.getStatus(), joined.getContentAsString(StandardCharsets.UTF_8));
    }
}
