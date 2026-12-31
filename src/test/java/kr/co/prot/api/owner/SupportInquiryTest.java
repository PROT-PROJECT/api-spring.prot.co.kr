package kr.co.prot.api.owner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.nio.charset.StandardCharsets;
import java.util.List;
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

/** 대표 고객센터 문의: 내 지점으로만 남기고, 본사가 답하면 대표에게 보인다 */
@SpringBootTest
@AutoConfigureMockMvc
class SupportInquiryTest {

    static final String TAG = "support-test";

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @Autowired JwtIssuer jwt;

    long owner, other, center, otherCenter, admin;

    long insert(String sql) {
        jdbc.sql(sql).update();
        return jdbc.sql("select last_insert_id()").query(Long.class).single();
    }

    long owner(String contact) {
        return insert("insert into owners (name, contact, email, password) values ('" + TAG + "', '" + contact + "', '" + contact + "@" + TAG + ".kr', 'x')");
    }

    long center(long ownerId, String code) {
        long id = insert("insert into centers (owner_id, name, code, business_number, address) values (" + ownerId + ", '" + TAG + "', '" + code + "', '4444444444', '서울')");
        jdbc.sql("insert into center_subscriptions (center_id, customer_key, is_exempt, status) values (:c, :k, 1, 'PENDING')").param("c", id).param("k", TAG + System.nanoTime()).update();
        jdbc.sql("update owners set center_id = :c where id = :o").param("c", id).param("o", ownerId).update();
        return id;
    }

    @BeforeEach
    void seed() {
        owner = owner("01000006801");
        other = owner("01000006802");
        center = center(owner, "QS6A1");
        otherCenter = center(other, "QS6B2");
        admin = insert("insert into admins (name, email, password, role) values ('" + TAG + "', '" + TAG + "@admin.kr', 'x', 'GENERAL')");
    }

    @AfterEach
    void clean() {
        List<Long> centers = List.of(center, otherCenter);
        jdbc.sql("delete from owner_support_inquiries where center_id in (:c)").param("c", centers).update();
        jdbc.sql("update owners set center_id = null where id in (:o)").param("o", List.of(owner, other)).update();
        jdbc.sql("delete from center_subscriptions where center_id in (:c)").param("c", centers).update();
        jdbc.sql("delete from centers where id in (:c)").param("c", centers).update();
        jdbc.sql("delete from owners where id in (:o)").param("o", List.of(owner, other)).update();
        jdbc.sql("delete from admins where id = :a").param("a", admin).update();
    }

    MockHttpServletResponse as(MockHttpServletRequestBuilder b, AccountType type, long id) throws Exception {
        return mvc.perform(b.header("Authorization", "Bearer " + jwt.issue(type, id, "http://x/")).header("X-Real-IP", "10.6.8.1").contentType("application/json")).andReturn().getResponse();
    }

    static String text(MockHttpServletResponse r) throws Exception {
        return r.getContentAsString(StandardCharsets.UTF_8);
    }

    @Test
    void ownerAsksAboutOwnBranchAndSeesTheAnswer() throws Exception {
        assertEquals(403, as(post("/api/owner/support-inquiries").content("{\"center_id\":" + otherCenter + ",\"type\":\"ETC\",\"title\":\"t\",\"content\":\"c\"}"), AccountType.OWNER, owner).getStatus());
        MockHttpServletResponse stored = as(post("/api/owner/support-inquiries").content("{\"type\":\"ETC\",\"title\":\"요금 문의\",\"content\":\"내용\"}"), AccountType.OWNER, owner);
        assertEquals(200, stored.getStatus(), text(stored));
        long id = jdbc.sql("select id from owner_support_inquiries where center_id = :c").param("c", center).query(Long.class).single();

        assertFalse(text(as(get("/api/owner/support-inquiries"), AccountType.OWNER, other)).contains("요금 문의"));
        MockHttpServletResponse answered = as(patch("/api/admin/support-inquiries/" + id + "/answer").content("{\"answer\":\"답변입니다\"}"), AccountType.ADMIN, admin);
        assertEquals(200, answered.getStatus(), text(answered));
        String mine = text(as(get("/api/owner/support-inquiries"), AccountType.OWNER, owner));
        assertTrue(mine.contains("답변입니다") && mine.contains("요금 문의"), mine);
    }
}
