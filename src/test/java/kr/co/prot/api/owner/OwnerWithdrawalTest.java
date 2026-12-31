package kr.co.prot.api.owner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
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
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** 대표 탈퇴: 이용 중인 지점이 있으면 막고, 끝난 뒤에는 비밀번호와 확인을 받아 계정만 지운다 */
@SpringBootTest
@AutoConfigureMockMvc
class OwnerWithdrawalTest {

    static final String TAG = "owner-withdraw-test";

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @Autowired JwtIssuer jwt;
    @Autowired kr.co.prot.api.scheduler.WithdrawnAccountEraser eraser;

    long owner, center;

    long insert(String sql) {
        jdbc.sql(sql).update();
        return jdbc.sql("select last_insert_id()").query(Long.class).single();
    }

    @BeforeEach
    void seed() {
        owner = insert("insert into owners (name, contact, email, password) values ('" + TAG + "', '01000006901', '" + TAG + "@t.kr', '" + new BCryptPasswordEncoder().encode("Passw0rd!") + "')");
        center = insert("insert into centers (owner_id, name, code, business_number, address) values (" + owner + ", '" + TAG + "', 'QW6A1', '5555555555', '서울')");
        jdbc.sql("insert into center_subscriptions (center_id, customer_key, is_exempt, status) values (:c, :k, 0, 'ACTIVE')").param("c", center).param("k", TAG + System.nanoTime()).update();
        // 실제 대표처럼 지금 센터가 그 지점이다
        jdbc.sql("update owners set center_id = :c where id = :o").param("c", center).param("o", owner).update();
    }

    @AfterEach
    void clean() {
        jdbc.sql("update owners set center_id = null where id = :o").param("o", owner).update();
        jdbc.sql("delete from center_subscriptions where center_id = :c").param("c", center).update();
        jdbc.sql("delete from centers where id = :c").param("c", center).update();
        jdbc.sql("delete from owners where id = :o").param("o", owner).update();
    }

    MockHttpServletResponse as(MockHttpServletRequestBuilder b) throws Exception {
        return mvc.perform(b.header("Authorization", "Bearer " + jwt.issue(AccountType.OWNER, owner, "http://x/")).header("X-Real-IP", "10.6.9.1").contentType("application/json")).andReturn().getResponse();
    }

    static String text(MockHttpServletResponse r) throws Exception {
        return r.getContentAsString(StandardCharsets.UTF_8);
    }

    @Test
    void withdrawsOnlyAfterEveryBranchHasEnded() throws Exception {
        String body = "{\"password\":\"Passw0rd!\",\"confirm\":true}";
        assertTrue(text(as(get("/api/owner/withdrawal"))).contains("\"can_withdraw\":false"));
        assertEquals(403, as(post("/api/owner/withdrawal").content(body)).getStatus());

        jdbc.sql("update center_subscriptions set status = 'ENDED', ended_at = now() where center_id = :c").param("c", center).update();
        MockHttpServletResponse ready = as(get("/api/owner/withdrawal"));
        assertTrue(text(ready).contains("\"can_withdraw\":true"), text(ready));
        assertEquals(403, as(post("/api/owner/withdrawal").content("{\"password\":\"wrong\",\"confirm\":true}")).getStatus());
        assertEquals(403, as(post("/api/owner/withdrawal").content("{\"password\":\"Passw0rd!\",\"confirm\":\"0\"}")).getStatus());
        // 웹의 FormData 는 RequestNormalizeFilter 를 거쳐 모든 값이 문자열로 온다
        MockHttpServletResponse done = as(post("/api/owner/withdrawal").content("{\"password\":\"Passw0rd!\",\"confirm\":\"1\"}"));
        assertEquals(200, done.getStatus(), text(done));
        assertEquals(401, as(get("/api/owner/withdrawal")).getStatus());
        // 7일 뒤 개인정보를 지울 수 있게 직접 탈퇴한 시각을 남긴다
        assertEquals(1, jdbc.sql("select count(*) from owners where id = :o and withdrawn_at is not null and name = :n").param("o", owner).param("n", TAG).query(Long.class).single());

        // 복구 기간이 지나면 이름, 연락처, 이메일, 비밀번호를 지운다. 지점은 남는다
        jdbc.sql("update owners set deleted_at = date_sub(now(), interval 8 day) where id = :o").param("o", owner).update();
        eraser.eraseAll();
        assertEquals(1, jdbc.sql("select count(*) from owners where id = :o and name = '알 수 없음' and contact is null and email is null and password = '' and personal_info_erased_at is not null").param("o", owner).query(Long.class).single());
        assertEquals(1, jdbc.sql("select count(*) from centers where id = :c and owner_id = :o").param("c", center).param("o", owner).query(Long.class).single());
    }
}
