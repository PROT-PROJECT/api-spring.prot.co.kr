package kr.co.prot.api.owner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.time.LocalDate;
import java.util.List;
import kr.co.prot.api.auth.AccountType;
import kr.co.prot.api.auth.JwtIssuer;
import kr.co.prot.api.common.Dates;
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

/** 지점 자료 내려받기와 이용 종료 뒤 30일. GET /api/owner/center-export */
@SpringBootTest
@AutoConfigureMockMvc
class CenterExportTest {

    static final String TAG = "exp-test";

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @Autowired JwtIssuer jwt;

    long owner, center, trainer, member, ticket;

    long insert(String sql) {
        jdbc.sql(sql).update();
        return jdbc.sql("select last_insert_id()").query(Long.class).single();
    }

    @BeforeEach
    void seed() {
        String u = String.format("%08d", System.nanoTime() % 100000000L);
        owner = insert("insert into owners (name, contact, email, password) values ('" + TAG + "', '01000004444', '" + TAG + u + "@t.kr', '" + new BCryptPasswordEncoder().encode(PASSWORD) + "')");
        center = insert("insert into centers (owner_id, name, code, business_number, address) values (" + owner + ", '" + TAG + "', 'X" + u.substring(4) + "', '1234567890', '서울')");
        jdbc.sql("update owners set center_id = :c where id = :o").param("c", center).param("o", owner).update();
        jdbc.sql("insert into center_subscriptions (center_id, customer_key, is_exempt, status) values (:c, :k, 1, 'PENDING')").param("c", center).param("k", TAG + u).update();
        trainer = insert("insert into trainers (name, contact, trainer_code) values ('" + TAG + "', '0107" + u.substring(1) + "', 'X" + u.substring(4) + "')");
        member = insert("insert into center_users (center_id, name, contact, joined_on) values (" + center + ", '=1+1', '01012345678', '2026-01-02')");
        jdbc.sql("insert into memberships (center_id, center_user_id, name, months, price, started_on, ended_on) values (:c, :m, '헬스 1개월', 1, 50000, '2026-01-02', '2026-02-01')").param("c", center).param("m", member).update();
        ticket = insert("insert into pt_tickets (center_id, center_user_id, trainer_id, name, type, lesson_count, lesson_minutes, price, started_on, expired_on) values ("
                + center + ", " + member + ", " + trainer + ", 'PT 10회', 'NORMAL', 10, 50, 500000, '2026-01-02', '2026-04-01')");
        jdbc.sql("insert into lessons (center_id, center_user_id, trainer_id, pt_ticket_id, round, scheduled_started_at, scheduled_ended_at, status, memo) values (:c, :m, :t, :k, 1, '2026-01-05 10:00:00', '2026-01-05 11:00:00', 'COMPLETED', '허리 디스크')")
                .param("c", center).param("m", member).param("t", trainer).param("k", ticket).update();
        jdbc.sql("insert into check_ins (center_id, center_user_id, method, checked_in_at, checked_in_on) values (:c, :m, 'QR', '2026-01-05 09:50:00', '2026-01-05')").param("c", center).param("m", member).update();
        jdbc.sql("insert into payments (center_id, center_user_id, pt_ticket_id, product_name, amount, method, status, paid_at) values (:c, :m, :k, 'PT 10회', 500000, 'CARD', 'PAID', '2026-01-02 12:00:00')")
                .param("c", center).param("m", member).param("k", ticket).update();
    }

    @AfterEach
    void clean() {
        for (String t : List.of("center_contracts", "settlement_items", "payments", "check_ins", "lessons", "pt_tickets", "memberships", "center_users", "center_subscriptions")) {
            jdbc.sql("delete from " + t + " where center_id = :c").param("c", center).update();
        }
        jdbc.sql("update owners set center_id = null where id = :o").param("o", owner).update();
        jdbc.sql("delete from centers where id = :c").param("c", center).update();
        jdbc.sql("delete from trainers where id = :t").param("t", trainer).update();
        jdbc.sql("delete from owners where id = :o").param("o", owner).update();
    }

    static final String PASSWORD = "Passw0rd!";

    MockHttpServletResponse download(String type, long ownerId) throws Exception {
        return download(type, ownerId, PASSWORD);
    }

    MockHttpServletResponse download(String type, long ownerId, String password) throws Exception {
        var request = get("/api/owner/center-export?type=" + type);
        if (password != null) {
            request.header("X-Reauth-Password", Base64.getEncoder().encodeToString(password.getBytes(StandardCharsets.UTF_8)));
        }
        return mvc.perform(request.header("X-Center-Id", center)
                .header("Authorization", "Bearer " + jwt.issue(AccountType.OWNER, ownerId, "http://x/")).header("X-Real-IP", "10.9.8.1")).andReturn().getResponse();
    }

    String csv(String type, int status) throws Exception {
        MockHttpServletResponse res = download(type, owner);
        String body = res.getContentAsString(StandardCharsets.UTF_8);
        assertEquals(status, res.getStatus(), body);
        return body;
    }

    void end(String status, String column, int daysAgo) {
        jdbc.sql("update center_subscriptions set is_exempt = 0, status = :s, ended_at = null, period_ended_on = null where center_id = :c").param("s", status).param("c", center).update();
        if (column != null) {
            jdbc.sql("update center_subscriptions set " + column + " = :d where center_id = :c").param("d", LocalDate.now(Dates.SEOUL).minusDays(daysAgo)).param("c", center).update();
        }
    }

    @Test
    void everySheetHasItsRows() throws Exception {
        String members = csv("members", 200);
        assertTrue(members.startsWith("\uFEFF이름,휴대폰 번호,이메일,가입일\r\n\"'=1+1\",\"010-1234-5678\",,\"2026-01-02\"\r\n"), members);
        String tickets = csv("tickets", 200);
        assertTrue(tickets.contains("\"회원권\",\"헬스 1개월\",,\"2026-01-02\",\"2026-02-01\",,\"50000\","), tickets);
        assertTrue(tickets.contains("\"PT\",\"PT 10회\",\"" + TAG + "\",\"2026-01-02\",\"2026-04-01\",\"10\",\"500000\","), tickets);
        assertTrue(csv("attendance", 200).contains("\"2026-01-05 09:50\",,"));
        assertTrue(csv("payments", 200).contains("\"PT 10회\",\"500000\",\"0\",\"카드\""));
        String lessons = csv("lessons", 200);
        assertTrue(lessons.contains("\"1\",\"완료\",\"50000\""), lessons);
        assertTrue(!lessons.contains("디스크"), "수업 메모(건강정보)는 넣지 않는다");
        // PROT 이용 계약과 마감한 정산
        jdbc.sql("insert into center_contracts (center_id, usage_started_on, free_months, discount_months, regular_supply_amount, admin_id) values (:c, '2026-01-01', 1, 0, 1000, 1)").param("c", center).update();
        jdbc.sql("insert into settlement_items (lesson_id, center_id, trainer_id, month, price, lesson_count, pay_rate, owner_id, closed_at) select id, center_id, trainer_id, '2026-01', 500000, 10, 50, :o, '2026-02-01 09:00:00' from lessons where center_id = :c")
                .param("o", owner).param("c", center).update();
        assertTrue(csv("contracts", 200).contains("\"2026-01-01\",\"1\",\"0\",,\"1000\",,"));
        String settlements = csv("settlements", 200);
        assertTrue(settlements.contains("\"2026-01\",\"" + TAG + "\"") && settlements.contains("\"500000\",\"10\",\"50\",\"2026-02-01 09:00\""), settlements);
        csv("health", 422);
    }

    @Test
    void onlyThePhoneColumnGetsHyphens() throws Exception {
        // 숫자만 있는 상품명은 전화번호 모양이어도 그대로 둔다
        jdbc.sql("insert into memberships (center_id, center_user_id, name, months, price, started_on, ended_on) values (:c, :m, '01099998888', 1, 1000, '2026-01-02', '2026-02-01')").param("c", center).param("m", member).update();
        String tickets = csv("tickets", 200);
        assertTrue(tickets.contains("\"회원권\",\"01099998888\","), tickets);
        assertTrue(!tickets.contains("010-9999-8888"), tickets);
        assertTrue(tickets.contains("\"010-1234-5678\""), "전화번호 열은 하이픈을 넣는다");
    }

    @Test
    void openForThirtyDaysAfterTheEnd() throws Exception {
        end("ENDED", "ended_at", 30);
        csv("members", 200);
        end("ENDED", "ended_at", 31);
        assertTrue(csv("members", 403).contains(CenterExportController.EXPIRED));
        // 끝낼 작업이 돌기 전(해지 예약)에는 결제한 기간의 끝부터 센다
        end("CANCEL_RESERVED", "period_ended_on", 30);
        csv("members", 200);
        end("ENDED", null, 0);
        csv("members", 403);
        // 기간이 지난 뒤 끝낸 해지는 화면의 이용 종료일(기간의 끝)부터 센다. 끝낸 날이 하루 늦어도 늘지 않는다
        end("ENDED", "ended_at", 30);
        jdbc.sql("update center_subscriptions set end_reason = 'CANCELED', period_ended_on = :p, cancel_requested_at = :r where center_id = :c")
                .param("p", LocalDate.now(Dates.SEOUL).minusDays(31)).param("r", LocalDate.now(Dates.SEOUL).minusDays(40)).param("c", center).update();
        csv("members", 403);
    }

    @Test
    void anEndedCenterAsksForThePasswordAgain() throws Exception {
        // 이용 중인 지점은 비밀번호 없이 받는다
        assertEquals(200, download("members", owner, null).getStatus());
        end("ENDED", "ended_at", 1);
        for (String bad : new String[] {null, "wrong"}) {
            MockHttpServletResponse res = download("members", owner, bad);
            assertEquals(403, res.getStatus());
            assertTrue(res.getContentAsString(StandardCharsets.UTF_8).contains(CenterExportController.REAUTH));
        }
        assertEquals(200, download("members", owner).getStatus());
        // 다섯 번 틀리면 맞는 비밀번호도 잠시 받지 않는다
        for (int i = 0; i < 5; i++) {
            assertEquals(403, download("members", owner, "wrong").getStatus());
        }
        assertEquals(403, download("members", owner).getStatus());
        // 해지 예약인데 결제한 기간이 지난 지점도 끝난 지점이다
        end("CANCEL_RESERVED", "period_ended_on", 1);
        assertEquals(403, download("members", owner, null).getStatus());
    }

    @Test
    void anotherOwnerCannotDownload() throws Exception {
        long other = insert("insert into owners (name, contact, email, password) values ('" + TAG + "-2', '01000005555', '" + TAG + System.nanoTime() + "@t.kr', 'x')");
        try {
            assertEquals(403, download("members", other).getStatus());
        } finally {
            jdbc.sql("delete from owners where id = :o").param("o", other).update();
        }
    }
}
