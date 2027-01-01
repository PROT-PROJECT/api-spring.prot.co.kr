package kr.co.prot.api.owner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import kr.co.prot.api.auth.AccountType;
import kr.co.prot.api.auth.JwtIssuer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** 대표 채팅 목록은 회원 메시지가 없어도 열리고, 트레이너 입사일은 보낼 때만 고친다 */
@SpringBootTest
@AutoConfigureMockMvc
class OwnerChatAndJoinedOnTest {

    static final AtomicInteger IP = new AtomicInteger(1);
    static final String TAG = "oc-chat-test";

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @Autowired JwtIssuer jwt;

    long owner;
    long center;
    long trainer;
    long centerTrainer;
    long user;
    long conversation;

    long insert(String sql) {
        jdbc.sql(sql).update();
        return jdbc.sql("select last_insert_id()").query(Long.class).single();
    }

    @BeforeEach
    void seed() {
        clean();
        owner = insert("insert into owners (name, contact, email, password) values ('" + TAG + "', '01055500001', '" + TAG + "@t.kr', 'x')");
        center = insert("insert into centers (owner_id, name, code, business_number, address, latitude, longitude) values (" + owner + ", '" + TAG + "', 'CHT01', '1234567890', '주소', 37.5, 127.1)");
        jdbc.sql("insert into center_subscriptions (center_id, is_exempt, status, customer_key) values (" + center + ", 1, 'PENDING', 'ck-" + TAG + "')").update();
        jdbc.sql("update owners set center_id = " + center + " where id = " + owner).update();
        trainer = insert("insert into trainers (name, trainer_code) values ('" + TAG + "', 'CHT1')");
        centerTrainer = insert("insert into center_trainers (center_id, trainer_id, status, joined_on) values (" + center + ", " + trainer + ", 'ACTIVE', '2026-01-02')");
        user = insert("insert into users (name) values ('" + TAG + "')");
        long centerUser = insert("insert into center_users (center_id, user_id, name, contact, joined_on) values (" + center + ", " + user + ", '" + TAG + "', '01055500002', '2026-01-02')");
        conversation = insert("insert into conversations (center_id, type, center_user_id) values (" + center + ", 'OWNER_USER', " + centerUser + ")");
    }

    @AfterEach
    void clean() {
        String centers = "(select id from centers where name = '" + TAG + "')";
        jdbc.sql("delete from messages where conversation_id in (select id from conversations where center_id in " + centers + ")").update();
        jdbc.sql("delete from conversations where center_id in " + centers).update();
        jdbc.sql("delete from center_users where center_id in " + centers).update();
        jdbc.sql("delete from center_trainers where center_id in " + centers).update();
        jdbc.sql("delete from center_subscriptions where center_id in " + centers).update();
        jdbc.sql("delete from centers where name = '" + TAG + "'").update();
        jdbc.sql("delete from owners where name = '" + TAG + "'").update();
        jdbc.sql("delete from trainers where name = '" + TAG + "'").update();
        jdbc.sql("delete from users where name = '" + TAG + "'").update();
    }

    String send(MockHttpServletRequestBuilder request, int status) throws Exception {
        var res = mvc.perform(request.header("Authorization", "Bearer " + jwt.issue(AccountType.OWNER, owner, "http://x/"))
                .header("X-Real-IP", "10.7.9." + IP.getAndIncrement())).andReturn().getResponse();
        String body = res.getContentAsString(StandardCharsets.UTF_8);
        assertEquals(status, res.getStatus(), body);
        return body;
    }

    String save(String joinedOn, int status) throws Exception {
        String field = joinedOn == null ? "" : ",\"joined_on\":\"" + joinedOn + "\"";
        return send(patch("/api/owner/center-trainers/" + centerTrainer).contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"" + TAG + "\",\"status\":\"ACTIVE\"" + field + "}"), status);
    }

    String joinedOn() {
        return jdbc.sql("select date_format(joined_on, '%Y-%m-%d') from center_trainers where id = " + centerTrainer).query(String.class).single();
    }

    @Test
    void opensChatWithoutAnyMemberMessage() throws Exception {
        String path = "/api/owner/conversations/" + conversation + "/messages";
        send(get(path), 200);
        jdbc.sql("insert into messages (conversation_id, sender_type, sender_id, type, body) values (" + conversation + ", 'owner', " + owner + ", 'TEXT', '안녕하세요')").update();
        send(get(path), 200);
    }

    @Test
    void memberCanReadTheChatFromTheOwner() throws Exception {
        jdbc.sql("update users set center_id = " + center + " where id = " + user).update();
        jdbc.sql("insert into messages (conversation_id, sender_type, sender_id, type, body) values (" + conversation + ", 'owner', " + owner + ", 'TEXT', '안녕하세요')").update();
        for (String path : new String[] {"/api/conversations", "/api/conversations/" + conversation, "/api/conversations/" + conversation + "/messages"}) {
            var res = mvc.perform(get(path).header("Authorization", "Bearer " + jwt.issue(AccountType.USER, user, "http://x/"))
                    .header("X-Real-IP", "10.7.9." + IP.getAndIncrement())).andReturn().getResponse();
            assertEquals(200, res.getStatus(), path + " " + res.getContentAsString(StandardCharsets.UTF_8));
        }
    }

    @Test
    void trainerCanReadTheChatFromTheOwner() throws Exception {
        jdbc.sql("update trainers set center_id = " + center + " where id = " + trainer).update();
        long chat = insert("insert into conversations (center_id, type, trainer_id) values (" + center + ", 'OWNER_TRAINER', " + trainer + ")");
        jdbc.sql("insert into messages (conversation_id, sender_type, sender_id, type, body) values (" + chat + ", 'owner', " + owner + ", 'TEXT', '안녕하세요')").update();
        for (String path : new String[] {"/api/trainer/conversations", "/api/trainer/conversations/" + chat, "/api/trainer/conversations/" + chat + "/messages", "/api/owner/conversations/" + chat + "/messages"}) {
            AccountType type = path.startsWith("/api/owner") ? AccountType.OWNER : AccountType.TRAINER;
            var res = mvc.perform(get(path).header("Authorization", "Bearer " + jwt.issue(type, type == AccountType.OWNER ? owner : trainer, "http://x/"))
                    .header("X-Real-IP", "10.7.9." + IP.getAndIncrement())).andReturn().getResponse();
            assertEquals(200, res.getStatus(), path + " " + res.getContentAsString(StandardCharsets.UTF_8));
        }
    }

    @Test
    void changesJoinedDateOnlyWhenSent() throws Exception {
        save(null, 200);
        assertEquals("2026-01-02", joinedOn());
        save("2025-03-04", 200);
        assertEquals("2025-03-04", joinedOn());
        String rejected = save("2999-01-01", 422);
        assertTrue(rejected.contains("입사일은 미래 날짜로 정할 수 없습니다."), rejected);
        save("2025-13-01", 422);
        assertEquals("2025-03-04", joinedOn());
    }

    @Test
    void keepsNameOnceResignedMembershipIsReactivated() throws Exception {
        jdbc.sql("update center_trainers set status = 'RESIGNED' where id = " + centerTrainer).update();
        save(null, 200);
        String rejected = send(patch("/api/owner/center-trainers/" + centerTrainer).contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"renamed\",\"status\":\"ACTIVE\"}"), 403);
        assertTrue(rejected.contains("퇴사한 적이 있는 트레이너의 이름은 바꿀 수 없습니다."), rejected);
    }

    void saveRoutine(long who, long centerUser, int status) throws Exception {
        jdbc.sql("update trainers set center_id = " + center + " where id = " + who).update();
        var res = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/trainer/routines")
                .header("Authorization", "Bearer " + jwt.issue(AccountType.TRAINER, who, "http://x/")).header("X-Real-IP", "10.7.9." + IP.getAndIncrement())
                .contentType(MediaType.APPLICATION_JSON).content("{\"center_user_id\":" + centerUser + ",\"is_draft\":true,\"title\":\"routine\",\"routine_exercises\":[]}")).andReturn().getResponse();
        assertEquals(status, res.getStatus(), res.getContentAsString(StandardCharsets.UTF_8));
    }

    @Test
    void endsCodeLinkOfPreviousTrainerOnReassignment() throws Exception {
        long next = insert("insert into trainers (name, trainer_code) values ('" + TAG + "', 'CHT2')");
        jdbc.sql("insert into center_trainers (center_id, trainer_id, status, joined_on) values (" + center + ", " + next + ", 'ACTIVE', '2026-01-02')").update();
        long centerUser = jdbc.sql("select id from center_users where center_id = " + center).query(Long.class).single();
        jdbc.sql("insert into trainer_users (trainer_id, center_user_id, source) values (" + trainer + ", " + centerUser + ", 'CODE')").update();
        jdbc.sql("insert into pt_tickets (center_id, center_user_id, trainer_id, type, name, lesson_count, lesson_minutes, price, started_on, expired_on) values ("
                + center + ", " + centerUser + ", " + trainer + ", 'PT', 'PT', 10, 50, 1000, curdate(), date_add(curdate(), interval 30 day))").update();
        send(patch("/api/owner/center-users/" + centerUser).contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"" + TAG + "\",\"contact\":\"01055500002\",\"trainer_id\":" + next + "}"), 200);
        assertEquals("TICKET", jdbc.sql("select source from trainer_users where trainer_id = " + trainer).query(String.class).single());
        // 이전 담당은 루틴을 저장하지 못하고 새 담당은 저장한다
        saveRoutine(trainer, centerUser, 403);
        saveRoutine(next, centerUser, 200);
        jdbc.sql("delete from routines where center_id = " + center).update();
        jdbc.sql("delete from trainer_users where center_user_id = " + centerUser).update();
        jdbc.sql("delete from pt_tickets where center_id = " + center).update();
    }
}
