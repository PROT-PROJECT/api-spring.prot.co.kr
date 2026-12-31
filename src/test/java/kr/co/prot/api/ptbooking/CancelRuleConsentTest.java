package kr.co.prot.api.ptbooking;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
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

/** 취소 규정 변경 동의. 스키마는 contract/ci/schema.sql 을 넣은 MySQL */
@SpringBootTest
@AutoConfigureMockMvc
class CancelRuleConsentTest {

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

    String change() {
        return jdbc.sql("select cancel_change from pt_tickets where id = :id").param("id", ticket).query((rs, n) -> rs.getString(1)).list().get(0);
    }

    @Test
    void ownerAsksExistingTicketHoldersAndMemberAnswers() throws Exception {
        String rule = "\"booking_cancel_policy\":\"HOURS_BEFORE\",\"booking_cancel_hours\":6,\"is_booking_restorable\":false";
        // 사유 없이 동의를 묻으면 422
        call(as(patch("/api/owner/center/booking-cancel-policy").header("X-Center-Id", center), AccountType.OWNER, owner, "{" + rule + ",\"asks_existing\":true}"), 422);
        assertNull(change());
        // 동의 요청: 이용권에 cancel_change 가 생기고 회원에게 알림이 하나 간다 (규정 그대로예요 알림은 가지 않는다)
        call(as(patch("/api/owner/center/booking-cancel-policy").header("X-Center-Id", center), AccountType.OWNER, owner, "{" + rule + ",\"asks_existing\":true,\"change_reason\":\"운영 변경\"}"), 200);
        assertTrue(change().contains("운영 변경"));
        assertEquals(1, jdbc.sql("select count(*) from notifications where notifiable_type = 'center' and notifiable_id = :c and type = 'PT_CANCEL_RULE_CHANGED' and account_id = :u")
                .param("c", center).param("u", user).query(Long.class).single());
        // 같은 조건 재저장은 요청을 그대로 둔다
        String before = change();
        call(as(patch("/api/owner/center/booking-cancel-policy").header("X-Center-Id", center), AccountType.OWNER, owner, "{" + rule + ",\"asks_existing\":true,\"change_reason\":\"다시\"}"), 200);
        assertEquals(before, change());
        // 회원: 요청 목록
        Map<String, Object> list = call(as(get("/api/cancel-rule-changes"), AccountType.USER, user, null), 200);
        assertEquals(1, ((java.util.List<?>) list.get("data")).size());
        // 남의 이용권, 값 없음, 동의
        call(as(patch("/api/pt-tickets/" + ticket + "/cancel-rule-change"), AccountType.USER, user, "{}"), 422);
        call(as(patch("/api/pt-tickets/" + ticket + "/cancel-rule-change"), AccountType.USER, user, "{\"is_agreed\":true}"), 200);
        assertEquals(1, jdbc.sql("select count(*) from consent_records where account_type = 'user' and account_id = :u and document = 'PT_CANCEL_RULE' and center_id = :c").param("u", user).param("c", center).query(Long.class).single());
        // 이미 답함
        call(as(patch("/api/pt-tickets/" + ticket + "/cancel-rule-change"), AccountType.USER, user, "{\"is_agreed\":false}"), 403);
        // 규정을 되돌리면 요청이 지워진다
        call(as(patch("/api/owner/center/booking-cancel-policy").header("X-Center-Id", center), AccountType.OWNER, owner, "{\"booking_cancel_policy\":\"PREVIOUS_DAY\",\"is_booking_restorable\":true}"), 200);
        assertNull(change());
    }

    @Test
    void changeAppliesOnlyWhenAgreedAndEffective() {
        String today = java.time.LocalDate.now(kr.co.prot.api.common.Dates.SEOUL).toString();
        String future = java.time.LocalDate.now(kr.co.prot.api.common.Dates.SEOUL).plusDays(5).toString();
        String base = "{\"cancel_policy\":\"HOURS_BEFORE\",\"cancel_hours\":6,\"is_restorable\":0,\"effective_on\":\"" + today + "\"";
        assertNull(CancelChange.applied(null));
        assertNull(CancelChange.applied(base + "}"));
        assertNull(CancelChange.applied(base + ",\"is_agreed\":0}"));
        assertNull(CancelChange.applied(base.replace(today, future) + ",\"is_agreed\":1}"));
        assertNotNull(CancelChange.applied(base + ",\"is_agreed\":1}"));
        Map<String, Object> t = new java.util.HashMap<>(Map.of("is_restorable", 1));
        assertTrue(CancelChange.restorableNow(t));
        t.put("cancel_change", base + ",\"is_agreed\":1}");
        assertFalse(CancelChange.restorableNow(t));
    }

    /** 복구 가능 표시는 복구 실행과 같이 동의해 적용된 변경을 반영한다 */
    @Test
    void restorableDisplayFollowsAppliedChange() {
        String today = java.time.LocalDate.now(kr.co.prot.api.common.Dates.SEOUL).toString();
        Map<String, Object> lesson = new java.util.HashMap<>();
        lesson.put("id", 0L); // 마감 여부를 보는 데 쓴다
        lesson.put("pt_ticket_id", ticket);
        lesson.put("is_late_canceled", 1);
        lesson.put("restored_at", null);
        jdbc.sql("update pt_tickets set is_restorable = 1, cancel_change = null where id = :id").param("id", ticket).update();
        assertTrue(kr.co.prot.api.trainerapp.TrainerLessonView.restorable(jdbc, lesson));
        String change = "{\"cancel_policy\":\"HOURS_BEFORE\",\"cancel_hours\":6,\"is_restorable\":0,\"effective_on\":\"" + today + "\",\"is_agreed\":1}";
        jdbc.sql("update pt_tickets set cancel_change = :c where id = :id").param("c", change).param("id", ticket).update();
        assertFalse(kr.co.prot.api.trainerapp.TrainerLessonView.restorable(jdbc, lesson));
    }
}
