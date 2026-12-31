package kr.co.prot.api.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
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
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** 처리위탁 합의 전 새 지점은 회원을 등록할 수 없고, 관리자가 합의 완료로 표시하면 풀린다 */
@SpringBootTest
@AutoConfigureMockMvc
class ProcessingAgreementTest {

    static final String TAG = "processing-agreement-test";

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @Autowired JwtIssuer jwt;

    long owner, center, admin;
    int ip = 1;

    long insert(String sql) {
        jdbc.sql(sql).update();
        return jdbc.sql("select last_insert_id()").query(Long.class).single();
    }

    @BeforeEach
    void seed() {
        String now = LocalDateTime.now().withNano(0).toString().replace('T', ' ');
        owner = insert("insert into owners (name, contact, email, password) values ('" + TAG + "', '01000006666', '" + TAG + "@x.kr', 'x')");
        String code = "P" + String.format("%04d", java.util.concurrent.ThreadLocalRandom.current().nextInt(10000));
        center = insert("insert into centers (owner_id, name, code, business_number, address, processing_agreement_required) values (" + owner + ", '" + TAG + "', '" + code + "', '6666666666', '서울', 1)");
        jdbc.sql("insert into center_subscriptions (center_id, customer_key, is_exempt, status) values (:c, :k, 1, 'PENDING')").param("c", center).param("k", TAG + System.nanoTime()).update();
        jdbc.sql("update owners set center_id = :c, updated_at = :n where id = :o").param("c", center).param("n", now).param("o", owner).update();
        admin = insert("insert into admins (name, email, password, role) values ('" + TAG + "', '" + TAG + System.nanoTime() + "@x.kr', 'x', 'SUPER')");
    }

    @AfterEach
    void clean() {
        for (String t : java.util.List.of("center_users", "center_subscriptions")) {
            jdbc.sql("delete from " + t + " where center_id = :c").param("c", center).update();
        }
        jdbc.sql("update owners set center_id = null where id = :o").param("o", owner).update();
        jdbc.sql("delete from centers where id = :c").param("c", center).update();
        jdbc.sql("delete from owners where id = :o").param("o", owner).update();
        jdbc.sql("delete from admins where id = :a").param("a", admin).update();
    }

    MockHttpServletResponse call(MockHttpServletRequestBuilder request, AccountType type, long id) throws Exception {
        return mvc.perform(request.header("Authorization", "Bearer " + jwt.issue(type, id, "http://x/")).header("X-Center-Id", center)
                .header("X-Real-IP", "10.9.7." + ip++).contentType("application/json")).andReturn().getResponse();
    }

    @Test
    void newCenterRegistersMembersOnlyAfterAdminMarksAgreement() throws Exception {
        String member = "{\"name\":\"새회원\",\"contact\":\"01098765432\"}";
        MockHttpServletResponse blocked = call(post("/api/owner/center-users").content(member), AccountType.OWNER, owner);
        assertTrue(blocked.getContentAsString(StandardCharsets.UTF_8).contains("처리위탁 합의"), blocked.getContentAsString(StandardCharsets.UTF_8));
        assertEquals(0, jdbc.sql("select count(*) from center_users where center_id = :c").param("c", center).query(Long.class).single());

        MockHttpServletResponse agreed = call(put("/api/admin/centers/" + center + "/processing-agreement").content("{\"agreed\":true}"), AccountType.ADMIN, admin);
        assertEquals(200, agreed.getStatus(), agreed.getContentAsString(StandardCharsets.UTF_8));

        MockHttpServletResponse ok = call(post("/api/owner/center-users").content(member), AccountType.OWNER, owner);
        assertEquals(200, ok.getStatus(), ok.getContentAsString(StandardCharsets.UTF_8));
        assertEquals(1, jdbc.sql("select count(*) from center_users where center_id = :c").param("c", center).query(Long.class).single());
    }
}
