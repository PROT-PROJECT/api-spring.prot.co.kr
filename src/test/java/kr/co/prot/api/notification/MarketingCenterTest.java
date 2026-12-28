package kr.co.prot.api.notification;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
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
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.databind.json.JsonMapper;

/** 지점 광고 수신. 스키마는 contract/ci/schema.sql 을 넣은 MySQL */
@SpringBootTest
@AutoConfigureMockMvc
class MarketingCenterTest {

    static final AtomicInteger IP = new AtomicInteger(1);
    static final JsonMapper JSON = JsonMapper.builder().build();
    static final String TAG = "cr-test";

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @Autowired JwtIssuer jwt;

    long owner;
    long center;
    long other;
    long user;
    long centerUser;
    long trainer;
    long ticket;

    static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 5000));

    static String code() {
        return "Q" + String.format("%04d", SEQ.getAndIncrement() % 10000);
    }

    long insert(String sql) {
        jdbc.sql(sql).update();
        return jdbc.sql("select last_insert_id()").query(Long.class).single();
    }

    @BeforeEach
    void seed() {
        clean();
        owner = insert("insert into owners (contact, email, name, password, created_at, updated_at) values ('0100000" + (int) (Math.random() * 9000 + 1000) + "', '" + TAG + System.nanoTime() + "@t.kr', '" + TAG + "', 'x', now(), now())");
        center = insert("insert into centers (address, business_number, code, name, owner_id, booking_cancel_policy, is_booking_restorable, created_at, updated_at) values ('주소', '1', '" + code() + "', '" + TAG + "', " + owner + ", 'PREVIOUS_DAY', 1, now(), now())");
        jdbc.sql("insert into center_subscriptions (center_id, customer_key, is_exempt, status, created_at, updated_at) values (" + center + ", '" + UUID.randomUUID() + "', 1, 'PENDING', now(), now())").update();
        other = insert("insert into centers (address, business_number, code, name, owner_id, created_at, updated_at) values ('주소', '1', '" + code() + "', '" + TAG + "2', " + owner + ", now(), now())");
        user = insert("insert into users (name, created_at, updated_at) values ('" + TAG + "', now(), now())");
        centerUser = insert("insert into center_users (center_id, user_id, contact, joined_on, name, created_at, updated_at) values (" + center + ", " + user + ", '01011112222', curdate(), '" + TAG + "', now(), now())");
        trainer = insert("insert into trainers (gender, name, trainer_code, created_at, updated_at) values ('M', '" + TAG + "', '" + code() + "', now(), now())");
        ticket = insert("insert into pt_tickets (center_id, center_user_id, trainer_id, name, type, lesson_count, lesson_minutes, price, started_on, expired_on, cancel_policy, is_restorable, created_at, updated_at) values ("
                + center + ", " + centerUser + ", " + trainer + ", 'PT', 'NORMAL', 10, 60, 1000, curdate() - interval 1 day, curdate() + interval 30 day, 'PREVIOUS_DAY', 1, now(), now())");
    }

    @AfterEach
    void clean() {
        jdbc.sql("delete from notifications where title like '" + TAG + "%'").update();
        jdbc.sql("delete from consent_records where account_type = 'user' and account_id in (select id from users where name = '" + TAG + "')").update();
        jdbc.sql("delete from pt_tickets where name = 'PT' and center_id in (select id from centers where name like '" + TAG + "%')").update();
        jdbc.sql("delete from center_users where name = '" + TAG + "'").update();
        jdbc.sql("delete from users where name = '" + TAG + "'").update();
        jdbc.sql("delete from trainers where name = '" + TAG + "'").update();
        jdbc.sql("delete from center_subscriptions where center_id in (select id from centers where name like '" + TAG + "%')").update();
        jdbc.sql("delete from centers where name like '" + TAG + "%'").update();
        jdbc.sql("delete from owners where name = '" + TAG + "'").update();
    }

    MockHttpServletRequestBuilder as(MockHttpServletRequestBuilder b, AccountType type, long id, String body) {
        b.header("Authorization", "Bearer " + jwt.issue(type, id, "http://x/")).header("X-Real-IP", "10.8.8." + IP.getAndIncrement());
        return body == null ? b : b.contentType("application/json").content(body);
    }

    @SuppressWarnings("unchecked")
    Map<String, Object> call(MockHttpServletRequestBuilder b, int expected) throws Exception {
        var res = mvc.perform(b).andReturn().getResponse();
        String s = res.getContentAsString(StandardCharsets.UTF_8);
        assertEquals(expected, res.getStatus(), s);
        return s.isEmpty() ? Map.of() : JSON.readValue(s, Map.class);
    }

    @Test
    void marketingConsentPerCenter() throws Exception {
        Map<String, Object> list = call(as(get("/api/marketing-centers"), AccountType.USER, user, null), 200);
        assertEquals(0, ((Number) ((Map<?, ?>) ((java.util.List<?>) list.get("data")).get(0)).get("is_enabled")).intValue());
        call(as(patch("/api/marketing-centers/" + center), AccountType.USER, user, "{\"is_enabled\":true}"), 200);
        call(as(patch("/api/marketing-centers/" + center), AccountType.USER, user, "{\"is_enabled\":true}"), 200);
        assertEquals(1, jdbc.sql("select count(*) from consent_records where account_type = 'user' and account_id = :u and document = 'MARKETING' and center_id = :c and withdrawn_at is null").param("u", user).param("c", center).query(Long.class).single());
        call(as(patch("/api/marketing-centers/" + center), AccountType.USER, user, "{}"), 422);
        // 연결되지 않은 지점
        call(as(patch("/api/marketing-centers/" + other), AccountType.USER, user, "{\"is_enabled\":true}"), 403);
        call(as(patch("/api/marketing-centers/99999999"), AccountType.USER, user, "{\"is_enabled\":true}"), 404);
        call(as(patch("/api/marketing-centers/" + center), AccountType.USER, user, "{\"is_enabled\":false}"), 200);
        assertEquals(0, jdbc.sql("select count(*) from consent_records where account_type = 'user' and account_id = :u and document = 'MARKETING' and center_id = :c and withdrawn_at is null").param("u", user).param("c", center).query(Long.class).single());
        // 트레이너 토큰으로는 회원 경로를 쓸 수 없다
        call(as(get("/api/marketing-centers"), AccountType.TRAINER, trainer, null), 401);
    }
}
