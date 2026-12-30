package kr.co.prot.api.consultation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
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

/** 회원의 상담 취소 */
@SpringBootTest
@AutoConfigureMockMvc
class ConsultationCancelTest {

    static final String TAG = "consult-cancel-test";
    static final AtomicInteger IP = new AtomicInteger(1);

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @Autowired JwtIssuer jwt;

    long owner, center, user, other, centerUser, otherCenterUser;
    final String now = LocalDateTime.now().withNano(0).toString().replace('T', ' ');

    long insert(String sql) {
        jdbc.sql(sql).update();
        return jdbc.sql("select last_insert_id()").query(Long.class).single();
    }

    @BeforeEach
    void seed() {
        owner = insert("insert into owners (name, contact, email, password) values ('" + TAG + "', '01000009991', '" + TAG + "@x.kr', 'x')");
        String code;
        do {
            code = "U" + String.format("%04d", java.util.concurrent.ThreadLocalRandom.current().nextInt(10000));
        } while (jdbc.sql("select count(*) from centers where code = :c").param("c", code).query(Long.class).single() > 0);
        center = insert("insert into centers (owner_id, name, code, business_number, address) values (" + owner + ", '" + TAG + "', '" + code + "', '9999999991', '서울')");
        jdbc.sql("insert into center_subscriptions (center_id, customer_key, is_exempt, status) values (:c, :k, 1, 'PENDING')").param("c", center).param("k", TAG + System.nanoTime()).update();
        user = insert("insert into users (name, contact, center_id, created_at, updated_at) values ('" + TAG + "', '01099990991', " + center + ", '" + now + "', '" + now + "')");
        other = insert("insert into users (name, contact, center_id, created_at, updated_at) values ('" + TAG + "', '01099990992', " + center + ", '" + now + "', '" + now + "')");
        centerUser = insert("insert into center_users (center_id, user_id, name, contact, joined_on, linked_at) values (" + center + ", " + user + ", '회원', '01099990991', '2026-01-01', '" + now + "')");
        otherCenterUser = insert("insert into center_users (center_id, user_id, name, contact, joined_on, linked_at) values (" + center + ", " + other + ", '다른', '01099990992', '2026-01-01', '" + now + "')");
    }

    @AfterEach
    void clean() {
        for (String t : List.of("consultations", "center_users", "center_subscriptions")) {
            jdbc.sql("delete from " + t + " where center_id = :c").param("c", center).update();
        }
        jdbc.sql("delete from users where id in (:u)").param("u", List.of(user, other)).update();
        jdbc.sql("delete from centers where id = :c").param("c", center).update();
        jdbc.sql("delete from owners where id = :o").param("o", owner).update();
    }

    long consultation(long cu, String status) {
        return insert("insert into consultations (center_id, center_user_id, purpose, visited_at, status, created_at, updated_at) values (" + center + ", " + cu + ", 'PT', '2036-01-05 10:00:00', '" + status + "', '" + now + "', '" + now + "')");
    }

    MockHttpServletResponse cancel(String id, long userId) throws Exception {
        return mvc.perform(patch("/api/consultations/" + id + "/cancel").header("X-Center-Id", center).header("Authorization", "Bearer " + jwt.issue(AccountType.USER, userId, "http://x/"))
                .header("X-Real-IP", "10.9.3." + IP.getAndIncrement())).andReturn().getResponse();
    }

    static String text(MockHttpServletResponse r) throws Exception {
        return r.getContentAsString(StandardCharsets.UTF_8);
    }

    @Test
    void memberCancelsAPendingConsultationOnce() throws Exception {
        long id = consultation(centerUser, "PENDING");
        MockHttpServletResponse r = cancel(String.valueOf(id), user);
        assertEquals(200, r.getStatus(), text(r));
        assertTrue(text(r).contains("\"status\":\"CANCELED\""), text(r));
        assertEquals("CANCELED", jdbc.sql("select status from consultations where id = :id").param("id", id).query(String.class).single());
        r = cancel(String.valueOf(id), user);
        assertEquals(403, r.getStatus(), text(r));
        assertTrue(text(r).contains("이미 취소한 상담입니다."), text(r));
    }

    @Test
    void onlyThePendingOwnConsultationCanBeCanceled() throws Exception {
        long accepted = consultation(centerUser, "ACCEPTED");
        long rejected = consultation(centerUser, "REJECTED");
        long theirs = consultation(otherCenterUser, "PENDING");
        assertEquals(403, cancel(String.valueOf(accepted), user).getStatus());
        assertEquals(403, cancel(String.valueOf(rejected), user).getStatus());
        MockHttpServletResponse r = cancel(String.valueOf(theirs), user);
        assertEquals(403, r.getStatus(), text(r));
        assertEquals("PENDING", jdbc.sql("select status from consultations where id = :id").param("id", theirs).query(String.class).single());
        assertEquals(404, cancel("99999999", user).getStatus());
        assertEquals(404, cancel("abc", user).getStatus());
    }

    @Test
    void ownerCanFilterTheCanceledOnes() throws Exception {
        long id = consultation(centerUser, "PENDING");
        assertEquals(200, cancel(String.valueOf(id), user).getStatus());
        MockHttpServletResponse r = mvc.perform(get("/api/owner/consultations?status=CANCELED&started_at=2020-01-01&ended_at=2099-12-31").header("X-Center-Id", center)
                .header("Authorization", "Bearer " + jwt.issue(AccountType.OWNER, owner, "http://x/")).header("X-Real-IP", "10.9.3." + IP.getAndIncrement())).andReturn().getResponse();
        assertEquals(200, r.getStatus(), text(r));
        assertTrue(text(r).contains("\"id\":" + id), text(r));
    }
}
