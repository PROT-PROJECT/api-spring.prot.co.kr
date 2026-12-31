package kr.co.prot.api.checkin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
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
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** 위치 동의 철회: 이용 사실과 비콘 값을 지우고, 비콘 체크인과 기기 위치를 받지 않는다 */
@SpringBootTest
@AutoConfigureMockMvc
class LocationWithdrawTest {

    static final String TAG = "location-withdraw-test";
    static final AtomicInteger IP = new AtomicInteger(1);

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @Autowired JwtIssuer jwt;

    long owner, center, user, centerUser;
    final String now = LocalDateTime.now().withNano(0).toString().replace('T', ' ');

    long insert(String sql) {
        jdbc.sql(sql).update();
        return jdbc.sql("select last_insert_id()").query(Long.class).single();
    }

    @BeforeEach
    void seed() {
        owner = insert("insert into owners (name, contact, email, password) values ('" + TAG + "', '01000007777', '" + TAG + "@x.kr', 'x')");
        String code;
        do {
            code = "L" + String.format("%04d", java.util.concurrent.ThreadLocalRandom.current().nextInt(10000));
        } while (jdbc.sql("select count(*) from centers where code = :c").param("c", code).query(Long.class).single() > 0);
        center = insert("insert into centers (owner_id, name, code, business_number, address, beacon_uuid) values (" + owner + ", '" + TAG + "', '" + code + "', '7777777777', '서울', 'E2C56DB5-DFFB-48D2-B060-D0F5A71096E0')");
        jdbc.sql("insert into center_subscriptions (center_id, customer_key, is_exempt, status) values (:c, :k, 1, 'PENDING')").param("c", center).param("k", TAG + System.nanoTime()).update();
        user = insert("insert into users (name, contact, center_id, location_agreed_at, created_at, updated_at) values ('" + TAG + "', '01099990077', " + center + ", '" + now + "', '" + now + "', '" + now + "')");
        centerUser = insert("insert into center_users (center_id, user_id, name, contact, joined_on, linked_at, created_at, updated_at) values (" + center + ", " + user + ", '회원', '01099990077', '2026-01-01', '" + now + "', '" + now + "', '" + now + "')");
        jdbc.sql("insert into consent_records (account_type, account_id, document, version, agreed_at) values ('user', :u, 'LOCATION_TERMS', '2027-01-06', :n)").param("u", user).param("n", now).update();
        jdbc.sql("insert into location_usages (account_type, account_id, type, created_at, updated_at) values ('user', :u, 'NEARBY_CENTERS', :n, :n)").param("u", user).param("n", now).update();
        jdbc.sql("insert into check_ins (center_id, center_user_id, method, beacon_minor, beacon_rssi, checked_in_at, checked_in_on) values (:c, :m, 'BEACON', 1, -60, '2026-01-02 09:00:00', '2026-01-02')").param("c", center).param("m", centerUser).update();
    }

    @AfterEach
    void clean() {
        jdbc.sql("delete from consent_records where account_type = 'user' and account_id = :u").param("u", user).update();
        jdbc.sql("delete from location_usages where account_id = :u").param("u", user).update();
        for (String t : java.util.List.of("check_ins", "center_users", "center_subscriptions")) {
            jdbc.sql("delete from " + t + " where center_id = :c").param("c", center).update();
        }
        jdbc.sql("delete from users where id = :u").param("u", user).update();
        jdbc.sql("delete from centers where id = :c").param("c", center).update();
        jdbc.sql("delete from owners where id = :o").param("o", owner).update();
    }

    MockHttpServletResponse call(MockHttpServletRequestBuilder request) throws Exception {
        return mvc.perform(request.header("X-Center-Id", center).header("Authorization", "Bearer " + jwt.issue(AccountType.USER, user, "http://x/"))
                .header("X-Real-IP", "10.9.6." + IP.getAndIncrement())).andReturn().getResponse();
    }

    long count(String sql) {
        return jdbc.sql(sql).param("u", user).query(Long.class).single();
    }

    @Test
    void withdrawalStopsBeaconCheckInAndDeviceLocation() throws Exception {
        // 번호가 같은 트레이너의 이용 기록은 남아야 한다
        jdbc.sql("insert into location_usages (account_type, account_id, type, created_at, updated_at) values ('trainer', :u, 'NEARBY_CENTERS', :n, :n)").param("u", user).param("n", now).update();

        MockHttpServletResponse withdrawn = call(delete("/api/users/me/location-agreement"));
        String body = withdrawn.getContentAsString(StandardCharsets.UTF_8);
        assertEquals(200, withdrawn.getStatus(), body);
        assertTrue(body.contains("\"location_agreed_at\":null"), body);
        assertEquals(0, count("select count(*) from users where id = :u and location_agreed_at is not null"));
        assertEquals(0, count("select count(*) from consent_records where account_type = 'user' and account_id = :u and withdrawn_at is null"));
        assertEquals(0, count("select count(*) from location_usages where account_type = 'user' and account_id = :u"));
        assertEquals(1, count("select count(*) from location_usages where account_type = 'trainer' and account_id = :u"));
        assertEquals(0, jdbc.sql("select count(*) from check_ins where center_id = :c and (beacon_minor is not null or beacon_rssi is not null)").param("c", center).query(Long.class).single());

        MockHttpServletResponse checkIn = call(post("/api/check-ins").contentType("application/json").content("{\"beacon_uuid\":\"E2C56DB5-DFFB-48D2-B060-D0F5A71096E0\"}"));
        String rejected = checkIn.getContentAsString(StandardCharsets.UTF_8);
        assertEquals(403, checkIn.getStatus(), rejected);
        assertTrue(rejected.contains("위치기반서비스 이용약관에 동의해야"), rejected);

        assertEquals(200, call(get("/api/centers").param("latitude", "37.5").param("longitude", "127.0").param("is_device_location", "1")).getStatus());
        assertEquals(0, count("select count(*) from location_usages where account_type = 'user' and account_id = :u"));
    }
}
