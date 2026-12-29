package kr.co.prot.api.owner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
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
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** 같은 사업자 안의 대표 이관. 두 지점 중 한 곳만 옮기면 이전 대표는 그 지점에 접근할 수 없다 */
@SpringBootTest
@AutoConfigureMockMvc
class CenterTransferTest {

    static final String TAG = "xfer-test";
    static final AtomicInteger IP = new AtomicInteger(1);

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @Autowired JwtIssuer jwt;

    final List<Long> owners = new ArrayList<>();
    final List<Long> centers = new ArrayList<>();
    long from, to, stranger, moved, kept, trainer;

    long insert(String sql) {
        jdbc.sql(sql).update();
        return jdbc.sql("select last_insert_id()").query(Long.class).single();
    }

    long owner(String mail) {
        long id = insert("insert into owners (name, contact, email, password) values ('" + TAG + "', '01000006666', '" + mail + "@" + TAG + ".kr', 'x')");
        owners.add(id);
        return id;
    }

    long center(long ownerId, String businessNumber) {
        String code = "Z" + String.format("%04d", System.nanoTime() % 10000);
        long id = insert("insert into centers (owner_id, name, code, business_number, address) values (" + ownerId + ", '" + TAG + "', '" + code + "', '" + businessNumber + "', '서울')");
        centers.add(id);
        jdbc.sql("insert into center_subscriptions (center_id, customer_key, is_exempt, status) values (:c, :k, 1, 'PENDING')").param("c", id).param("k", TAG + System.nanoTime()).update();
        return id;
    }

    @BeforeEach
    void seed() {
        from = owner("from");
        to = owner("to");
        stranger = owner("stranger");
        moved = center(from, "1111111111");
        kept = center(from, "1111111111");
        center(to, "1111111111");
        center(stranger, "2222222222");
        jdbc.sql("update owners set center_id = :c where id = :o").param("c", moved).param("o", from).update();
        trainer = insert("insert into trainers (name, contact, trainer_code) values ('" + TAG + "', '01000007777', 'Z9999')");
        jdbc.sql("insert into center_trainers (center_id, trainer_id, status, joined_on) values (:c, :t, 'ACTIVE', '2026-01-01')").param("c", moved).param("t", trainer).update();
        long member = insert("insert into center_users (center_id, name, contact, joined_on) values (" + moved + ", '회원', '01000008888', '2026-01-01')");
        long ticket = insert("insert into pt_tickets (center_id, center_user_id, trainer_id, name, type, lesson_count, lesson_minutes, price, started_on, expired_on) values ("
                + moved + ", " + member + ", " + trainer + ", 'PT', 'NORMAL', 10, 50, 0, '2026-01-01', '2026-12-31')");
        jdbc.sql("insert into lessons (center_id, center_user_id, trainer_id, pt_ticket_id, round, scheduled_started_at, scheduled_ended_at, ended_at, status, satisfaction, satisfaction_opinion) "
                        + "values (:c, :m, :t, " + ticket + ", 1, '2026-01-05 10:00:00', '2026-01-05 11:00:00', '2026-01-05 11:00:00', 'COMPLETED', 5, '이전 대표에게만')")
                .param("c", moved).param("m", member).param("t", trainer).update();
        jdbc.sql("insert into notifications (account_type, account_id, type, title, message, notifiable_type, notifiable_id) values ('owner', :o, 'OWNER_LESSON_DISPUTED', '수업', '회원 이름', 'center', :c)")
                .param("o", from).param("c", moved).update();
    }

    @AfterEach
    void clean() {
        jdbc.sql("delete from notifications where account_type = 'owner' and account_id in (:o)").param("o", owners).update();
        jdbc.sql("update owners set center_id = null where id in (:o)").param("o", owners).update();
        for (String t : List.of("center_transfers", "lessons", "pt_tickets", "center_users", "center_trainers", "center_subscriptions")) {
            jdbc.sql("delete from " + t + " where center_id in (:c)").param("c", centers).update();
        }
        jdbc.sql("delete from centers where id in (:c)").param("c", centers).update();
        jdbc.sql("delete from trainers where id = :t").param("t", trainer).update();
        jdbc.sql("delete from owners where id in (:o)").param("o", owners).update();
    }

    MockHttpServletResponse call(MockHttpServletRequestBuilder b, long ownerId, Long centerId) throws Exception {
        if (centerId != null) {
            b.header("X-Center-Id", centerId);
        }
        return mvc.perform(b.header("Authorization", "Bearer " + jwt.issue(AccountType.OWNER, ownerId, "http://x/")).header("X-Real-IP", "10.9.7." + IP.getAndIncrement()))
                .andReturn().getResponse();
    }

    String body(MockHttpServletResponse r) throws Exception {
        return r.getContentAsString(StandardCharsets.UTF_8);
    }

    MockHttpServletResponse request(String mail) throws Exception {
        return call(post("/api/owner/center-transfers").contentType("application/json").content("{\"email\":\"" + mail + "@" + TAG + ".kr\"}"), from, moved);
    }

    long pending() {
        return jdbc.sql("select id from center_transfers where center_id = :c and status = 'REQUESTED'").param("c", moved).query(Long.class).single();
    }

    @Test
    void onlySameBusinessCanReceiveAndOnlyOnce() throws Exception {
        for (String mail : new String[] {"stranger", "nobody", "from"}) {
            MockHttpServletResponse r = request(mail);
            assertTrue(body(r).contains(CenterTransferController.NO_RECEIVER), body(r));
        }
        assertEquals(200, request("to").getStatus());
        assertTrue(body(request("to")).contains(CenterTransferController.ALREADY_REQUESTED));
        long id = pending();
        // 받는 대표만 확인한다
        assertEquals(403, call(patch("/api/owner/center-transfers/" + id + "/accept"), from, null).getStatus());
        assertEquals(403, call(patch("/api/owner/center-transfers/" + id + "/accept"), stranger, null).getStatus());
        assertEquals(200, call(patch("/api/owner/center-transfers/" + id + "/close"), to, null).getStatus());
        assertEquals("DECLINED", jdbc.sql("select status from center_transfers where id = :id").param("id", id).query(String.class).single());
        assertEquals(403, call(patch("/api/owner/center-transfers/" + id + "/accept"), to, null).getStatus());
    }

    void end(long ownerId) {
        jdbc.sql("update center_subscriptions s join centers c on c.id = s.center_id set s.is_exempt = 0, s.status = 'ENDED' where c.owner_id = :o").param("o", ownerId).update();
    }

    @Test
    void unpaidCentersCanReceiveButNotSend() throws Exception {
        end(from);
        assertEquals(403, request("to").getStatus());
        assertEquals(0, jdbc.sql("select count(*) from center_transfers where center_id = :c").param("c", moved).query(Long.class).single());
        jdbc.sql("update center_subscriptions set is_exempt = 1 where center_id = :c").param("c", moved).update();
        assertEquals(200, request("to").getStatus());
        // 받는 대표의 지점이 결제 전이어도 요청을 보고 확인한다
        end(to);
        jdbc.sql("update owners set center_id = (select min(id) from centers where owner_id = :o) where id = :o").param("o", to).update();
        assertEquals(403, call(get("/api/owner/dashboard"), to, null).getStatus());
        assertEquals(200, call(get("/api/owner/center-transfers"), to, null).getStatus());
        MockHttpServletResponse accepted = call(patch("/api/owner/center-transfers/" + pending() + "/accept"), to, null);
        assertEquals(200, accepted.getStatus(), body(accepted));
    }

    @Test
    void acceptMovesOneCenterOnly() throws Exception {
        assertTrue(body(call(get("/api/owner/center-trainers/satisfaction"), from, moved)).contains("이전 대표에게만"));
        assertEquals(200, request("to").getStatus());
        long id = pending();
        MockHttpServletResponse accepted = call(patch("/api/owner/center-transfers/" + id + "/accept"), to, null);
        assertEquals(200, accepted.getStatus(), body(accepted));
        assertEquals(403, call(patch("/api/owner/center-transfers/" + id + "/accept"), to, null).getStatus());

        // 이전 대표: 옮긴 지점은 막히고, 저장된 지점은 남은 지점이 되고, 알림은 지워진다
        assertEquals(403, call(get("/api/owner/dashboard"), from, moved).getStatus());
        assertEquals(kept, jdbc.sql("select center_id from owners where id = :o").param("o", from).query(Long.class).single());
        assertEquals(200, call(get("/api/owner/dashboard"), from, null).getStatus());
        assertEquals(0, jdbc.sql("select count(*) from notifications where account_type = 'owner' and account_id = :o").param("o", from).query(Long.class).single());

        // 새 대표: 지점이 보이고, 이관 전 수업의 의견은 보이지 않고 점수는 남는다
        assertEquals(200, call(get("/api/owner/dashboard"), to, moved).getStatus());
        String summary = body(call(get("/api/owner/center-trainers/satisfaction"), to, moved));
        assertTrue(!summary.contains("이전 대표에게만") && summary.contains(TAG), summary);
        String list = body(call(get("/api/owner/center-transfers"), to, null));
        assertTrue(list.contains("\"status\":\"ACCEPTED\"") && list.contains("\"is_received\":1"), list);
    }
}
