package kr.co.prot.api.owner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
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
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** 상담 완료와 결과: 수락한 상담을 방문일부터 완료하고, 완료한 상담에 결과를 적으면 회원이 보고 처음 본 시각이 남는다 */
@SpringBootTest
@AutoConfigureMockMvc
class OwnerConsultationResultTest {

    static final String TAG = "consult-result-test";

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @Autowired JwtIssuer jwt;

    long owner, center, user, centerUser;

    long insert(String sql) {
        jdbc.sql(sql).update();
        return jdbc.sql("select last_insert_id()").query(Long.class).single();
    }

    @BeforeEach
    void seed() {
        owner = insert("insert into owners (name, contact, email, password) values ('" + TAG + "', '01000006911', '" + TAG + "@t.kr', 'x')");
        center = insert("insert into centers (owner_id, name, code, business_number, address) values (" + owner + ", '" + TAG + "', 'QW6B1', '5555555556', '서울')");
        jdbc.sql("insert into center_subscriptions (center_id, customer_key, is_exempt, status) values (:c, :k, 1, 'ACTIVE')").param("c", center).param("k", TAG + System.nanoTime()).update();
        jdbc.sql("update owners set center_id = :c where id = :o").param("c", center).param("o", owner).update();
        user = insert("insert into users (name, contact) values ('" + TAG + "', '01000006912')");
        centerUser = insert("insert into center_users (center_id, user_id, name, contact, joined_on) values (" + center + ", " + user + ", '" + TAG + "', '01000006912', curdate())");
    }

    @AfterEach
    void clean() {
        jdbc.sql("delete from consultations where center_id = :c").param("c", center).update();
        jdbc.sql("delete from center_users where center_id = :c").param("c", center).update();
        jdbc.sql("delete from users where id = :u").param("u", user).update();
        jdbc.sql("update owners set center_id = null where id = :o").param("o", owner).update();
        jdbc.sql("delete from center_subscriptions where center_id = :c").param("c", center).update();
        jdbc.sql("delete from centers where id = :c").param("c", center).update();
        jdbc.sql("delete from owners where id = :o").param("o", owner).update();
    }

    long consultation(String status, int daysFromToday) {
        jdbc.sql("insert into consultations (center_id, center_user_id, purpose, visited_at, status, created_at, updated_at) values (:c, :m, 'PT', :v, :s, now(), now())")
                .param("c", center).param("m", centerUser).param("v", LocalDateTime.now(Dates.SEOUL).plusDays(daysFromToday)).param("s", status).update();
        return jdbc.sql("select max(id) from consultations where center_id = :c").param("c", center).query(Long.class).single();
    }

    MockHttpServletResponse as(AccountType type, long id, MockHttpServletRequestBuilder b) throws Exception {
        return mvc.perform(b.header("Authorization", "Bearer " + jwt.issue(type, id, "http://x/")).header("X-Real-IP", "10.6.9.2").contentType("application/json")).andReturn().getResponse();
    }

    static String text(MockHttpServletResponse r) throws Exception {
        return r.getContentAsString(StandardCharsets.UTF_8);
    }

    String column(long id, String column) {
        return jdbc.sql("select cast(" + column + " as char) from consultations where id = :id").param("id", id).query((rs, n) -> String.valueOf(rs.getString(1))).single();
    }

    @Test
    void completesThenRecordsAResultTheMemberSeesOnce() throws Exception {
        for (long blocked : List.of(consultation("PENDING", -1), consultation("ACCEPTED", 1))) {
            assertEquals(403, as(AccountType.OWNER, owner, patch("/api/owner/consultations/" + blocked + "/complete")).getStatus());
        }
        long id = consultation("ACCEPTED", -1);
        String result = "{\"result\":\"주 2회 PT 를 안내했어요\"}";
        assertEquals(403, as(AccountType.OWNER, owner, patch("/api/owner/consultations/" + id + "/result").content(result)).getStatus());

        MockHttpServletResponse done = as(AccountType.OWNER, owner, patch("/api/owner/consultations/" + id + "/complete"));
        assertEquals(200, done.getStatus(), text(done));
        jdbc.sql("update consultations set completed_at = '2026-12-01 10:00:00' where id = :id").param("id", id).update();
        assertEquals(200, as(AccountType.OWNER, owner, patch("/api/owner/consultations/" + id + "/complete")).getStatus());
        assertEquals("2026-12-01 10:00:00", column(id, "completed_at"));

        assertEquals(422, as(AccountType.OWNER, owner, patch("/api/owner/consultations/" + id + "/result").content("{}")).getStatus());
        // 결과를 적기 전에 열면 본 것으로 남기지 않는다
        as(AccountType.USER, user, get("/api/consultations/" + id));
        assertEquals("null", column(id, "result_viewed_at"));
        assertEquals(200, as(AccountType.OWNER, owner, patch("/api/owner/consultations/" + id + "/result").content(result)).getStatus());

        MockHttpServletResponse seen = as(AccountType.USER, user, get("/api/consultations/" + id));
        assertTrue(text(seen).contains("주 2회 PT 를 안내했어요"), text(seen));
        assertTrue(text(seen).contains("\"result_viewed_at\":null"), text(seen));
        assertTrue(!"null".equals(column(id, "result_viewed_at")));
    }

    @Test
    void otherPeopleCannotTouchAndAWithdrawnMemberGetsNoResult() throws Exception {
        long id = consultation("ACCEPTED", -1);
        String result = "{\"result\":\"안내\"}";
        long otherOwner = insert("insert into owners (name, contact, email, password) values ('" + TAG + "-2', '01000006913', '" + TAG + "2@t.kr', 'x')");
        long otherCenter = insert("insert into centers (owner_id, name, code, business_number, address) values (" + otherOwner + ", '" + TAG + "-2', 'QW6B2', '5555555559', '서울')");
        jdbc.sql("insert into center_subscriptions (center_id, customer_key, is_exempt, status) values (:c, :k, 1, 'ACTIVE')").param("c", otherCenter).param("k", TAG + System.nanoTime()).update();
        jdbc.sql("update owners set center_id = :c where id = :o").param("c", otherCenter).param("o", otherOwner).update();
        long otherUser = insert("insert into users (name, contact) values ('" + TAG + "-2', '01000006914')");
        try {
            assertEquals(403, as(AccountType.OWNER, otherOwner, patch("/api/owner/consultations/" + id + "/complete")).getStatus());
            assertEquals("null", column(id, "completed_at"));
            assertEquals(200, as(AccountType.OWNER, owner, patch("/api/owner/consultations/" + id + "/complete")).getStatus());
            assertEquals(403, as(AccountType.OWNER, otherOwner, patch("/api/owner/consultations/" + id + "/result").content(result)).getStatus());
            assertEquals(200, as(AccountType.OWNER, owner, patch("/api/owner/consultations/" + id + "/result").content(result)).getStatus());
            assertEquals(403, as(AccountType.USER, otherUser, get("/api/consultations/" + id)).getStatus());
            assertEquals("null", column(id, "result_viewed_at"));

            // 지점 제공 동의를 철회해 연결이 끊긴 뒤 탈퇴해도 같다
            for (String link : List.of("user_id = " + user + ", withdrawn_user_id = null", "user_id = null, withdrawn_user_id = " + user)) {
                jdbc.sql("update center_users set " + link + " where id = :m").param("m", centerUser).update();
                jdbc.sql("update users set deleted_at = now() where id = :u").param("u", user).update();
                MockHttpServletResponse r = as(AccountType.OWNER, owner, patch("/api/owner/consultations/" + id + "/result").content("{\"result\":\"다시\"}"));
                assertEquals(403, r.getStatus(), text(r));
                assertTrue(text(as(AccountType.OWNER, owner, get("/api/owner/consultations"))).contains("\"member_withdrawn\":true"));
            }
            assertEquals("안내", column(id, "result"));
        } finally {
            jdbc.sql("update owners set center_id = null where id = :o").param("o", otherOwner).update();
            jdbc.sql("delete from center_subscriptions where center_id = :c").param("c", otherCenter).update();
            jdbc.sql("delete from centers where id = :c").param("c", otherCenter).update();
            jdbc.sql("delete from owners where id = :o").param("o", otherOwner).update();
            jdbc.sql("delete from users where id = :u").param("u", otherUser).update();
        }
    }
}
