package kr.co.prot.api.pthealth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import kr.co.prot.api.auth.AccountType;
import kr.co.prot.api.auth.JwtIssuer;
import kr.co.prot.api.scheduler.ScheduledCommands;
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

/** PT 건강정보 (PHP PtHealthRecordsTest 와 같은 흐름). 키는 시험용 임시 키이고 PHP 가 만든 암호문도 읽는지 본다 */
@SpringBootTest(properties = "APP_KEY=base64:BezQ3SGeqHyUF/5H+eR+b9lwbEfgNjR3A+671aCnTy8=")
@AutoConfigureMockMvc
class PtHealthRecordsTest {

    static final AtomicInteger IP = new AtomicInteger(1);
    static final JsonMapper JSON = JsonMapper.builder().build();
    static final String TAG = "ph-test";
    static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 5000));

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @Autowired JwtIssuer jwt;
    @Autowired ScheduledCommands scheduled;

    long owner;
    long center;
    long user;
    long centerUser;
    long first;
    long second;
    long ticket;

    static String code() {
        return "H" + String.format("%04d", SEQ.getAndIncrement() % 10000);
    }

    long insert(String sql) {
        jdbc.sql(sql).update();
        return jdbc.sql("select last_insert_id()").query(Long.class).single();
    }

    @BeforeEach
    void seed() {
        clean();
        owner = insert("insert into owners (contact, email, name, password, created_at, updated_at) values ('0100000" + (int) (Math.random() * 9000 + 1000) + "', '" + TAG + System.nanoTime() + "@t.kr', '" + TAG + "', 'x', now(), now())");
        center = insert("insert into centers (address, business_number, code, name, owner_id, created_at, updated_at) values ('주소', '1', '" + code() + "', '" + TAG + "', " + owner + ", now(), now())");
        jdbc.sql("insert into center_subscriptions (center_id, customer_key, is_exempt, status, created_at, updated_at) values (" + center + ", '" + java.util.UUID.randomUUID() + "', 1, 'ACTIVE', now(), now())").update();
        user = insert("insert into users (name, created_at, updated_at) values ('" + TAG + "', now(), now())");
        centerUser = insert("insert into center_users (center_id, user_id, contact, joined_on, name, created_at, updated_at) values (" + center + ", " + user + ", '01011112222', curdate(), '" + TAG + "', now(), now())");
        first = trainer();
        second = trainer();
        ticket = insert("insert into pt_tickets (center_id, center_user_id, trainer_id, name, type, lesson_count, lesson_minutes, price, started_on, expired_on, created_at, updated_at) values ("
                + center + ", " + centerUser + ", " + first + ", 'PT', 'NORMAL', 10, 60, 1000, curdate() - interval 1 day, curdate() + interval 30 day, now(), now())");
    }

    long trainer() {
        long t = insert("insert into trainers (gender, name, trainer_code, created_at, updated_at) values ('M', '" + TAG + "', '" + code() + "', now(), now())");
        jdbc.sql("insert into center_trainers (center_id, trainer_id, status, joined_on, created_at, updated_at) values (" + center + ", " + t + ", 'ACTIVE', curdate(), now(), now())").update();
        return t;
    }

    @AfterEach
    void clean() {
        jdbc.sql("delete from pt_health_access_logs where pt_ticket_id in (select id from pt_tickets where name = 'PT' and center_id in (select id from centers where name = '" + TAG + "'))").update();
        jdbc.sql("delete from pt_health_records where center_id in (select id from centers where name = '" + TAG + "')").update();
        jdbc.sql("delete from consent_records where account_type = 'user' and account_id in (select id from users where name = '" + TAG + "')").update();
        jdbc.sql("delete from lessons where center_id in (select id from centers where name = '" + TAG + "')").update();
        jdbc.sql("delete from pt_tickets where name = 'PT' and center_id in (select id from centers where name = '" + TAG + "')").update();
        jdbc.sql("delete from center_users where name = '" + TAG + "'").update();
        jdbc.sql("delete from users where name = '" + TAG + "'").update();
        jdbc.sql("delete from center_trainers where trainer_id in (select id from trainers where name = '" + TAG + "')").update();
        jdbc.sql("delete from trainers where name = '" + TAG + "'").update();
        jdbc.sql("delete from center_subscriptions where center_id in (select id from centers where name = '" + TAG + "')").update();
        jdbc.sql("delete from centers where name = '" + TAG + "'").update();
        jdbc.sql("delete from owners where name = '" + TAG + "'").update();
    }

    MockHttpServletRequestBuilder as(MockHttpServletRequestBuilder b, AccountType type, long id, String body) {
        b.header("Authorization", "Bearer " + jwt.issue(type, id, "http://x/")).header("X-Real-IP", "10.9.9." + IP.getAndIncrement()).header("X-Center-Id", center);
        return body == null ? b : b.contentType("application/json").content(body);
    }

    @SuppressWarnings("unchecked")
    Map<String, Object> call(MockHttpServletRequestBuilder b, int expected) throws Exception {
        var res = mvc.perform(b).andReturn().getResponse();
        String s = res.getContentAsString(StandardCharsets.UTF_8);
        assertEquals(expected, res.getStatus(), s);
        return s.isEmpty() ? Map.of() : JSON.readValue(s, Map.class);
    }

    @SuppressWarnings("unchecked")
    List<Map<String, Object>> read(long trainer) throws Exception {
        return (List<Map<String, Object>>) call(as(get("/api/trainer/center-users/" + centerUser + "/health-records"), AccountType.TRAINER, trainer, null), 200).get("data");
    }

    Map<String, Object> consent(long userId, String body, int expected) throws Exception {
        return call(as(patch("/api/pt-tickets/" + ticket + "/health-consent"), AccountType.USER, userId, body), expected);
    }

    Map<String, Object> write(long trainer, String body, int expected) throws Exception {
        return call(as(put("/api/trainer/pt-tickets/" + ticket + "/health-record"), AccountType.TRAINER, trainer, body), expected);
    }

    long count(String sql) {
        return jdbc.sql(sql).query(Long.class).single();
    }

    @Test
    void onlyConsentedAssignedTrainerWritesAndHandoverAndRefusalDelete() throws Exception {
        String body = "{\"pain_parts\":\"왼쪽 무릎\",\"avoid_moves\":\"점프\",\"intensity_notes\":null}";
        write(first, body, 403);
        long strangerId = insert("insert into users (name, created_at, updated_at) values ('" + TAG + "', now(), now())");
        consent(strangerId, "{\"is_agreed\":true}", 403);
        consent(user, "{\"is_agreed\":true}", 200);
        consent(user, "{\"is_agreed\":true}", 200);
        assertEquals(1, count("select count(*) from consent_records where account_type = 'user' and account_id = " + user + " and document = 'PT_HEALTH' and version = '2027-01-06'"));
        write(first, body, 200);
        // 저장된 값은 평문이 아니다
        String stored = jdbc.sql("select pain_parts from pt_health_records where pt_ticket_id = :t").param("t", ticket).query(String.class).single();
        assertNotEquals("왼쪽 무릎", stored);
        assertTrue(stored.startsWith("eyJ"));
        assertEquals("왼쪽 무릎", read(first).get(0).get("pain_parts"));
        assertNull(read(first).get(0).get("intensity_notes"));
        write(second, body, 403);

        jdbc.sql("update pt_tickets set trainer_id = :t where id = :id").param("t", second).param("id", ticket).update();
        assertEquals(0, read(first).size());
        assertEquals(0, read(second).size());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> list = (List<Map<String, Object>>) call(as(get("/api/health-consents"), AccountType.USER, user, null), 200).get("data");
        assertEquals("HANDOVER", list.get(0).get("status"));

        consent(user, "{\"is_agreed\":true}", 200);
        assertEquals("점프", read(second).get(0).get("avoid_moves"));

        consent(user, "{\"is_agreed\":false}", 200);
        assertEquals(0, count("select count(*) from pt_health_records where center_id = " + center));
        assertNotNull(jdbc.sql("select withdrawn_at from consent_records where account_id = :u and document = 'PT_HEALTH'").param("u", user).query((rs, n) -> rs.getTimestamp(1)).list().get(0));
        // 접근 기록에는 값이 없다
        assertEquals(0, count("select count(*) from pt_health_access_logs where pt_ticket_id = " + ticket + " and action not in ('AGREE', 'DELETE', 'READ', 'WRITE')"));
        assertTrue(count("select count(*) from pt_health_access_logs where pt_ticket_id = " + ticket + " and action = 'WRITE' and account_type = 'trainer'") >= 1);
    }

    @Test
    void validationAndPhpMadeCiphertext() throws Exception {
        consent(user, "{}", 422);
        consent(user, "{\"is_agreed\":\"maybe\"}", 422);
        consent(user, "{\"is_agreed\":true}", 200);
        // present: 칸이 없으면 422, null 이나 빈 글은 통과, 200자 넘으면 422
        write(first, "{\"pain_parts\":\"a\"}", 422);
        write(first, "{\"pain_parts\":\"" + "가".repeat(201) + "\",\"avoid_moves\":null,\"intensity_notes\":null}", 422);
        write(first, "{\"pain_parts\":5,\"avoid_moves\":null,\"intensity_notes\":null}", 422);
        write(first, "{\"pain_parts\":\"" + "가".repeat(200) + "\",\"avoid_moves\":\"\",\"intensity_notes\":null}", 200);
        assertNull(read(first).get(0).get("avoid_moves"));
        // PHP 가 같은 키로 만든 암호문을 읽는다
        jdbc.sql("update pt_health_records set intensity_notes = :v where pt_ticket_id = :t").param("v", "eyJpdiI6Inl4RnpxdUsxOWNQRDdQL28rSEZ3SlE9PSIsInZhbHVlIjoiTmpka3hXQllJVlBpc3d1aEozdit3Zz09IiwibWFjIjoiN2Q3M2M4N2JmMzJiOTRmMTlkZGMxOGQ1NmY1NDdlNDYyMTE5ZGJiMGM4MjRiYmE3ODA0Njk4ZGZiYTk2YTg3NyIsInRhZyI6IiJ9").param("t", ticket).update();
        assertEquals("왼쪽 무릎", read(first).get(0).get("intensity_notes"));
    }

    @Test
    void accessRequiresActiveCenterMembershipContractAndLiveMember() throws Exception {
        consent(user, "{\"is_agreed\":true}", 200);
        String body = "{\"pain_parts\":\"무릎\",\"avoid_moves\":null,\"intensity_notes\":null}";
        write(first, body, 200);
        // 소속이 끝나면 막힌다
        jdbc.sql("update center_trainers set status = 'INACTIVE' where trainer_id = :t").param("t", first).update();
        assertEquals(0, read(first).size());
        write(first, body, 403);
        jdbc.sql("update center_trainers set status = 'ACTIVE' where trainer_id = :t").param("t", first).update();
        assertEquals(1, read(first).size());
        // 탈퇴한 회원의 기록은 트레이너에게 막힌다
        jdbc.sql("update users set deleted_at = now() where id = :u").param("u", user).update();
        assertEquals(0, read(first).size());
        jdbc.sql("update users set deleted_at = null where id = :u").param("u", user).update();
        // 환불하면 계약이 끝난 것이다
        jdbc.sql("update pt_tickets set refunded_at = now() where id = :id").param("id", ticket).update();
        assertEquals(0, read(first).size());
        consent(user, "{\"is_agreed\":true}", 403);
    }

    @Test
    void accessFollowsTheRosterRow() throws Exception {
        consent(user, "{\"is_agreed\":true}", 200);
        String body = "{\"pain_parts\":\"무릎\",\"avoid_moves\":null,\"intensity_notes\":null}";
        write(first, body, 200);
        // 지점이 명부에서 지운 경우
        jdbc.sql("update center_users set deleted_at = now() where id = :id").param("id", centerUser).update();
        assertEquals(0, read(first).size());
        write(first, body, 403);
        jdbc.sql("update center_users set deleted_at = null, user_id = null where id = :id").param("id", centerUser).update();
        assertEquals(0, read(first).size());
        write(first, body, 403);
        jdbc.sql("update center_users set user_id = :u where id = :id").param("u", user).param("id", centerUser).update();
        assertEquals(1, read(first).size());
    }

    @Test
    void centerConsentWithdrawalDeletesThatCentersRecords() throws Exception {
        consent(user, "{\"is_agreed\":true}", 200);
        write(first, "{\"pain_parts\":\"무릎\",\"avoid_moves\":null,\"intensity_notes\":null}", 200);
        // 같은 회원의 다른 지점 기록과 같은 지점의 다른 회원 기록은 남는다
        String other = "insert into pt_health_records (pt_ticket_id, user_id, center_id, trainer_id, consented_at, created_at, updated_at) values (";
        jdbc.sql(other + (ticket + 1000000) + ", " + user + ", " + (center + 1000000) + ", " + first + ", now(), now(), now())").update();
        jdbc.sql(other + (ticket + 2000000) + ", " + (user + 1000000) + ", " + center + ", " + first + ", now(), now(), now())").update();
        String others = " from pt_health_records where pt_ticket_id in (" + (ticket + 1000000) + ", " + (ticket + 2000000) + ")";
        call(as(post("/api/center-users/" + center + "/withdraw-consent"), AccountType.USER, user, null), 200);
        assertEquals(0, count("select count(*) from pt_health_records where center_id = " + center + " and user_id = " + user));
        assertEquals(2, count("select count(*)" + others));
        jdbc.sql("delete" + others).update();
        assertEquals(0, count("select count(*) from consent_records where account_type = 'user' and account_id = " + user + " and document = 'PT_HEALTH' and withdrawn_at is null"));
        assertEquals(1, count("select count(*) from pt_health_access_logs where pt_ticket_id = " + ticket + " and action = 'DELETE' and account_type = 'user'"));
    }

    @Test
    void purgeDeletesEndedContractsAndWithdrawsConsentOnlyWhenNoneLeft() throws Exception {
        consent(user, "{\"is_agreed\":true}", 200);
        long other = insert("insert into pt_tickets (center_id, center_user_id, trainer_id, name, type, lesson_count, lesson_minutes, price, started_on, expired_on, created_at, updated_at) values ("
                + center + ", " + centerUser + ", " + first + ", 'PT', 'NORMAL', 10, 60, 1000, curdate() - interval 1 day, curdate() + interval 30 day, now(), now())");
        call(as(patch("/api/pt-tickets/" + other + "/health-consent"), AccountType.USER, user, "{\"is_agreed\":true}"), 200);
        assertEquals(2, count("select count(*) from pt_health_records where center_id = " + center));
        // 첫 이용권만 만료 → 둘째가 남아 동의는 철회되지 않는다
        jdbc.sql("update pt_tickets set expired_on = curdate() - interval 1 day where id = :id").param("id", ticket).update();
        scheduled.purgePtHealthRecords();
        assertEquals(1, count("select count(*) from pt_health_records where center_id = " + center));
        assertEquals(0, count("select count(*) from consent_records where account_id = " + user + " and document = 'PT_HEALTH' and withdrawn_at is not null"));
        jdbc.sql("update pt_tickets set expired_on = curdate() - interval 1 day where id = :id").param("id", other).update();
        scheduled.purgePtHealthRecords();
        assertEquals(0, count("select count(*) from pt_health_records where center_id = " + center));
        assertTrue(count("select count(*) from consent_records where account_id = " + user + " and document = 'PT_HEALTH' and withdrawn_at is not null") >= 1);
    }
}
