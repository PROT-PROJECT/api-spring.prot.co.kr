package kr.co.prot.api.owner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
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

    private void end() {
        jdbc.sql("update center_subscriptions set status = 'ENDED', ended_at = now() where center_id = :c").param("c", center).update();
    }

    @Test
    void endedOnIsTheLastUsedDay() throws Exception {
        // 결제한 기간 안에 해지하면 끝내는 작업은 다음 날 돌지만 이용 종료일은 기간의 마지막 날이다
        jdbc.sql("update center_subscriptions set status = 'ENDED', end_reason = 'CANCELED', period_ended_on = '2026-12-20', cancel_requested_at = '2026-12-10 09:00:00', ended_at = '2026-12-21 00:10:00' where center_id = :c")
                .param("c", center).update();
        assertTrue(text(as(get("/api/owner/withdrawal"))).contains("\"ended_on\":\"2026-12-20\""));
        // 결제 실패로 끝나면 끝낸 날이다
        jdbc.sql("update center_subscriptions set end_reason = 'PAYMENT_FAILED' where center_id = :c").param("c", center).update();
        assertTrue(text(as(get("/api/owner/withdrawal"))).contains("\"ended_on\":\"2026-12-21\""));
    }

    @Test
    void unconfirmedPaymentAndUnsettledLessonsBlock() throws Exception {
        end();
        // 끝난 지점은 환불과 정산만 열고 새 결제 등록은 막는다
        assertEquals(200, as(get("/api/owner/payments")).getStatus());
        assertEquals(422, as(post("/api/owner/payments/999999999/refund-records").content("{}")).getStatus());
        assertEquals(403, as(post("/api/owner/payments").content("{}")).getStatus());
        assertEquals(403, as(get("/api/owner/center-users")).getStatus());
        long payment = insert("insert into subscription_payments (center_subscription_id, order_id, is_scheduled, period_started_on, period_ended_on, supply_amount, tax_amount, amount, status) "
                + "select id, concat('" + TAG + "', id), 0, curdate(), curdate(), 0, 0, 0, 'CONFIRMING' from center_subscriptions where center_id = " + center);
        assertTrue(text(as(get("/api/owner/withdrawal"))).contains("PAYMENT_CHECKING"));
        jdbc.sql("delete from subscription_payments where id = :id").param("id", payment).update();

        long member = insert("insert into center_users (center_id, name, contact, joined_on) values (" + center + ", '" + TAG + "', '01000006902', curdate())");
        long trainer = insert("insert into trainers (name, gender, trainer_code, contact) values ('" + TAG + "', 'MALE', 'QW6T1', '01000006903')");
        long ticket = insert("insert into pt_tickets (center_id, center_user_id, trainer_id, name, type, lesson_count, lesson_minutes, price, started_on, expired_on) values ("
                + center + ", " + member + ", " + trainer + ", '" + TAG + "', 'PAID', 1, 50, 0, date_sub(curdate(), interval 60 day), date_sub(curdate(), interval 1 day))");
        insert("insert into lessons (center_id, center_user_id, trainer_id, pt_ticket_id, round, scheduled_started_at, scheduled_ended_at, status) values ("
                + center + ", " + member + ", " + trainer + ", " + ticket + ", 1, date_sub(now(), interval 40 day), date_sub(now(), interval 40 day), 'COMPLETED')");
        try {
            // 정산을 쓴 적 없는 지점의 수업은 막지 않는다
            assertTrue(text(as(get("/api/owner/withdrawal"))).contains("\"can_withdraw\":true"));
            // 정산 설정만 있고 트레이너 지급률 행이 없어도 센다
            jdbc.sql("insert into center_settlement_settings (center_id, closing_day) values (:c, 1)").param("c", center).update();
            assertTrue(text(as(get("/api/owner/withdrawal"))).contains("SETTLEMENT"));
            // 지급률이 비어 있는 설정 행만 있어도 센다
            jdbc.sql("delete from center_settlement_settings where center_id = :c").param("c", center).update();
            jdbc.sql("insert into trainer_pay_settings (center_id, trainer_id, employment_type) values (:c, :t, 'FREELANCE')").param("c", center).param("t", trainer).update();
            assertTrue(text(as(get("/api/owner/withdrawal"))).contains("SETTLEMENT"));
            // 이용이 끝난 지점에서도 지급률을 정하고 마감하면 풀린다
            jdbc.sql("insert into center_trainers (center_id, trainer_id, status, joined_on) values (:c, :t, 'ACTIVE', date_sub(curdate(), interval 60 day))").param("c", center).param("t", trainer).update();
            MockHttpServletResponse rate = as(patch("/api/owner/settlement-setting/trainers/" + trainer).content("{\"employment_type\":\"FREELANCE\",\"pay_rate\":50}"));
            assertEquals(200, rate.getStatus(), text(rate));
            String month = jdbc.sql("select date_format(date_sub(now(), interval 40 day), '%Y-%m')").query(String.class).single();
            MockHttpServletResponse closed = as(post("/api/owner/settlements/close").content("{\"month\":\"" + month + "\"}"));
            assertEquals(200, closed.getStatus(), text(closed));
            assertTrue(text(as(get("/api/owner/withdrawal"))).contains("\"can_withdraw\":true"));
        } finally {
            for (String table : new String[]{"settlement_items", "trainer_pay_settings", "center_settlement_settings", "center_trainers", "lessons", "pt_tickets", "center_users"}) {
                jdbc.sql("delete from " + table + " where center_id = :c").param("c", center).update();
            }
            jdbc.sql("delete from trainers where id = :t").param("t", trainer).update();
        }
    }

    @Test
    void withdrawsOnlyAfterEveryBranchHasEnded() throws Exception {
        String body = "{\"password\":\"Passw0rd!\",\"confirm\":true}";
        assertTrue(text(as(get("/api/owner/withdrawal"))).contains("\"can_withdraw\":false"));
        assertEquals(403, as(post("/api/owner/withdrawal").content(body)).getStatus());

        // 탈퇴 전에 받은 토큰을 탈퇴 뒤에 다시 쓴다
        String token = "Bearer " + jwt.issue(AccountType.OWNER, owner, "http://x/");
        end();
        MockHttpServletResponse ready = as(get("/api/owner/withdrawal"));
        assertTrue(text(ready).contains("\"can_withdraw\":true"), text(ready));
        assertEquals(403, as(post("/api/owner/withdrawal").content("{\"password\":\"wrong\",\"confirm\":true}")).getStatus());
        for (String confirm : new String[]{"", ",\"confirm\":\"0\"", ",\"confirm\":\"true\""}) {
            assertEquals(403, as(post("/api/owner/withdrawal").content("{\"password\":\"Passw0rd!\"" + confirm + "}")).getStatus());
        }
        // 웹의 FormData 는 RequestNormalizeFilter 를 거쳐 모든 값이 문자열로 온다
        MockHttpServletResponse done = as(post("/api/owner/withdrawal").content("{\"password\":\"Passw0rd!\",\"confirm\":\"1\"}"));
        assertEquals(200, done.getStatus(), text(done));
        for (String path : new String[]{"/api/owner/withdrawal", "/api/owner/center", "/api/owner/owners/me"}) {
            assertEquals(401, mvc.perform(get(path).header("Authorization", token)).andReturn().getResponse().getStatus(), path);
        }
        MockHttpServletResponse again = mvc.perform(post("/api/owner/sign-in").header("X-Real-IP", "10.6.9.2").contentType("application/json")
                .content("{\"code\":\"QW6A1\",\"password\":\"Passw0rd!\"}")).andReturn().getResponse();
        assertEquals(403, again.getStatus(), text(again));
        // 7일 뒤 개인정보를 지울 수 있게 직접 탈퇴한 시각을 남긴다
        assertEquals(1, jdbc.sql("select count(*) from owners where id = :o and withdrawn_at is not null and name = :n").param("o", owner).param("n", TAG).query(Long.class).single());

        // 복구 기간이 지나면 이름, 연락처, 이메일, 비밀번호를 지운다. 지점은 남는다
        jdbc.sql("update owners set deleted_at = date_sub(now(), interval 8 day) where id = :o").param("o", owner).update();
        eraser.eraseAll();
        assertEquals(1, jdbc.sql("select count(*) from owners where id = :o and name = '알 수 없음' and contact is null and email is null and password = '' and personal_info_erased_at is not null").param("o", owner).query(Long.class).single());
        assertEquals(1, jdbc.sql("select count(*) from centers where id = :c and owner_id = :o").param("c", center).param("o", owner).query(Long.class).single());
    }
}
