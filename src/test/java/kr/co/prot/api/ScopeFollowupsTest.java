package kr.co.prot.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import kr.co.prot.api.auth.AccountType;
import kr.co.prot.api.auth.JwtIssuer;
import kr.co.prot.api.common.Dates;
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

/** 담당, 소속, 역할에 따른 접근 범위 (PHP 와 같은 규칙) */
@SpringBootTest(properties = "prot.environment=local")
@AutoConfigureMockMvc
class ScopeFollowupsTest {

    static final String TAG = "scope-fu";
    static final String CONTACT = "01066660123";
    static final AtomicInteger IP = new AtomicInteger(1);
    static final JsonMapper JSON = JsonMapper.builder().build();

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @Autowired JwtIssuer jwt;
    @Autowired ScheduledCommands scheduled;

    long owner;
    long center;
    long user;
    long centerUser;
    long trainer;
    long membership;

    long insert(String sql) {
        jdbc.sql(sql).update();
        return jdbc.sql("select last_insert_id()").query(Long.class).single();
    }

    static String code(String prefix) {
        return prefix + String.format("%04d", System.nanoTime() / 1000 % 10000);
    }

    long center(String code) {
        long id = insert("insert into centers (owner_id, name, code, business_number, address) values (" + owner + ", '" + TAG + "', '" + code + "', '1234567890', '서울')");
        jdbc.sql("insert into center_subscriptions (center_id, is_exempt, status, customer_key) values (" + id + ", 1, 'ACTIVE', '" + TAG + id + "')").update();
        return id;
    }

    long trainer(String code) {
        return insert("insert into trainers (name, trainer_code) values ('" + TAG + "', '" + code + "')");
    }

    long join(long centerId, long trainerId, String status) {
        return insert("insert into center_trainers (center_id, trainer_id, status, joined_on) values (" + centerId + ", " + trainerId + ", '" + status + "', '2026-01-02')");
    }

    @BeforeEach
    void seed() {
        clean();
        owner = insert("insert into owners (name, contact, email, password) values ('" + TAG + "', '01066660001', '" + TAG + "@t.kr', 'x')");
        center = center(code("S"));
        jdbc.sql("update owners set center_id = " + center + " where id = " + owner).update();
        user = insert("insert into users (name, contact, center_id) values ('" + TAG + "', '" + CONTACT + "', " + center + ")");
        centerUser = insert("insert into center_users (center_id, user_id, name, contact, joined_on) values (" + center + ", " + user + ", '" + TAG + "', '" + CONTACT + "', curdate())");
        trainer = trainer(code("T"));
        membership = join(center, trainer, "ACTIVE");
    }

    @AfterEach
    void clean() {
        String centers = "(select id from centers where name = '" + TAG + "')";
        String trainers = "(select id from trainers where name like '" + TAG + "%')";
        String users = "(select id from users where name = '" + TAG + "')";
        jdbc.sql("delete from messages where conversation_id in (select id from conversations where center_id in " + centers + ")").update();
        jdbc.sql("delete from trainer_blocks where trainer_id in " + trainers).update();
        for (String table : List.of("routines", "lessons", "pt_bookings", "conversations", "inquiries", "pt_tickets")) {
            jdbc.sql("delete from " + table + " where center_id in " + centers).update();
        }
        jdbc.sql("delete from notifications where account_type = 'user' and account_id in " + users).update();
        jdbc.sql("delete from blocks where user_id in " + users).update();
        jdbc.sql("delete from trainer_users where trainer_id in " + trainers).update();
        jdbc.sql("delete from center_users where center_id in " + centers).update();
        jdbc.sql("delete from center_trainers where center_id in " + centers).update();
        jdbc.sql("delete from center_subscriptions where center_id in " + centers).update();
        jdbc.sql("delete from centers where name = '" + TAG + "'").update();
        jdbc.sql("delete from owners where name = '" + TAG + "'").update();
        jdbc.sql("delete from trainers where name like '" + TAG + "%'").update();
        jdbc.sql("delete from users where name = '" + TAG + "'").update();
        jdbc.sql("delete from admins where name = '" + TAG + "'").update();
        jdbc.sql("delete from contact_verifications where contact = :c").param("c", CONTACT).update();
    }

    Map<String, Object> send(MockHttpServletRequestBuilder request, String token, String body, int status) throws Exception {
        request.header("X-Real-IP", "10.6.6." + IP.getAndIncrement()).header("X-Center-Id", center);
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        if (body != null) {
            request.contentType("application/json").content(body);
        }
        var res = mvc.perform(request).andReturn().getResponse();
        String text = res.getContentAsString(StandardCharsets.UTF_8);
        assertEquals(status, res.getStatus(), text);
        @SuppressWarnings("unchecked")
        Map<String, Object> map = JSON.readValue(text, Map.class);
        return map;
    }

    String token(AccountType type, long id) {
        return jwt.issue(type, id, "http://x/");
    }

    long count(String sql) {
        return jdbc.sql(sql).query(Long.class).single();
    }

    @Test
    void routineWritesAndRemindersFollowOngoingAssignment() throws Exception {
        long ticket = insert("insert into pt_tickets (center_id, center_user_id, trainer_id, name, type, lesson_count, lesson_minutes, price, started_on, expired_on) values ("
                + center + ", " + centerUser + ", " + trainer + ", 'PT', 'NORMAL', 10, 60, 1000, curdate(), curdate() + interval 30 day)");
        jdbc.sql("insert into trainer_users (trainer_id, center_user_id, source) values (" + trainer + ", " + centerUser + ", 'TICKET')").update();
        String body = "{\"center_user_id\":" + centerUser + ",\"is_draft\":true,\"title\":\"하체\",\"routine_exercises\":[]}";
        String edit = "{\"is_draft\":true,\"title\":\"상체\",\"routine_exercises\":[]}";
        send(post("/api/trainer/routines"), token(AccountType.TRAINER, trainer), body, 200);
        long routine = count("select id from routines where center_user_id = " + centerUser);
        send(patch("/api/trainer/routines/" + routine), token(AccountType.TRAINER, trainer), edit, 200);
        jdbc.sql("update pt_tickets set lesson_count = 1 where id = " + ticket).update();
        jdbc.sql("insert into lessons (center_id, center_user_id, trainer_id, pt_ticket_id, round, status, scheduled_started_at, scheduled_ended_at) values (" + center + ", " + centerUser + ", " + trainer + ", " + ticket + ", 1, 'COMPLETED', now() - interval 9 day, now() - interval 9 day)").update();
        // 다른 트레이너를 코드로 등록만 해 둔 것은 담당을 넘긴 것이 아니다
        long codeOnly = trainer(code("C"));
        join(center, codeOnly, "ACTIVE");
        jdbc.sql("insert into trainer_users (trainer_id, center_user_id, source) values (" + codeOnly + ", " + centerUser + ", 'CODE')").update();
        send(post("/api/trainer/routines"), token(AccountType.TRAINER, trainer), body, 200);
        send(patch("/api/trainer/routines/" + routine), token(AccountType.TRAINER, trainer), edit, 200);
        LocalDateTime now = LocalDateTime.now(Dates.SEOUL);
        jdbc.sql("update routines set is_draft = 0, is_start_alarm_on = 1, start_alarm_time = :at, repeat_weekdays = '[\"MON\",\"TUE\",\"WED\",\"THU\",\"FRI\",\"SAT\",\"SUN\"]', updated_at = now() - interval 2 day where id = :id")
                .param("at", now.format(DateTimeFormatter.ofPattern("HH:mm"))).param("id", routine).update();

        String reminders = "select count(*) from notifications where account_type = 'user' and account_id = " + user + " and type = 'ROUTINE_REMINDER'";
        scheduled.routineReminders();
        assertEquals(1, count(reminders));
        jdbc.sql("delete from notifications where account_type = 'user' and account_id = " + user).update();

        long next = trainer(code("N"));
        join(center, next, "ACTIVE");
        // 코드로 먼저 등록했던 트레이너도 수업한 뒤 담당이 바뀌면 같다
        jdbc.sql("update trainer_users set source = 'CODE' where trainer_id = " + trainer + " and center_user_id = " + centerUser).update();
        jdbc.sql("update pt_tickets set trainer_id = " + next + ", lesson_count = 10 where id = " + ticket).update();
        jdbc.sql("insert into trainer_users (trainer_id, center_user_id, source) values (" + next + ", " + centerUser + ", 'TICKET')").update();

        send(post("/api/trainer/routines"), token(AccountType.TRAINER, trainer), body, 403);
        send(patch("/api/trainer/routines/" + routine), token(AccountType.TRAINER, trainer), edit, 403);
        send(post("/api/trainer/routines"), token(AccountType.TRAINER, next), body, 200);
        scheduled.routineReminders();
        assertEquals(0, count(reminders));
    }

    @Test
    void resignedTrainerNameIsNotChanged() throws Exception {
        String ownerToken = token(AccountType.OWNER, owner);
        String url = "/api/owner/center-trainers/" + membership;
        send(patch(url), ownerToken, "{\"name\":\"" + TAG + "-a\",\"status\":\"ACTIVE\"}", 200);
        jdbc.sql("update center_trainers set status = 'RESIGNED' where id = " + membership).update();

        send(patch(url), ownerToken, "{\"name\":\"" + TAG + "-b\",\"status\":\"RESIGNED\"}", 403);
        send(patch(url), ownerToken, "{\"name\":\"" + TAG + "-b\",\"status\":\"ACTIVE\"}", 403);
        assertEquals(1, count("select count(*) from trainers where id = " + trainer + " and name = '" + TAG + "-a'"));
        assertEquals(1, count("select count(*) from center_trainers where id = " + membership + " and status = 'RESIGNED'"));

        send(patch(url), ownerToken, "{\"name\":\"" + TAG + "-a\",\"status\":\"RESIGNED\",\"joined_on\":\"2026-02-03\"}", 200);
        assertEquals(1, count("select count(*) from center_trainers where id = " + membership + " and joined_on = '2026-02-03'"));
        send(patch(url), ownerToken, "{\"name\":\"" + TAG + "-a\",\"status\":\"ACTIVE\"}", 200);
    }

    @Test
    void resignedTrainerCannotReadOldChatButMemberCan() throws Exception {
        jdbc.sql("update trainers set center_id = " + center + " where id = " + trainer).update();
        long chat = insert("insert into conversations (center_id, type, center_user_id, trainer_id) values (" + center + ", 'USER_TRAINER', " + centerUser + ", " + trainer + ")");
        String mine = "/api/trainer/conversations/" + chat;
        String member = "/api/conversations/" + chat;
        send(get(mine), token(AccountType.TRAINER, trainer), null, 200);
        long message = insert("insert into messages (conversation_id, sender_type, sender_id, type, body) values (" + chat + ", 'trainer', " + trainer + ", 'TEXT', 'hello')");
        jdbc.sql("insert into trainer_blocks (trainer_id, user_id) values (" + trainer + ", " + user + ")").update();
        jdbc.sql("update center_users set name = 'roster' where id = " + centerUser).update();
        assertEquals("roster", blockedName());

        jdbc.sql("update center_trainers set status = 'RESIGNED' where id = " + membership).update();
        assertEquals(TAG, blockedName());
        send(get(mine), token(AccountType.TRAINER, trainer), null, 403);
        send(get(mine + "/messages"), token(AccountType.TRAINER, trainer), null, 403);
        List<?> old = (List<?>) send(get(member + "/messages"), token(AccountType.USER, user), null, 200).get("data");
        assertEquals(message, ((Number) ((Map<?, ?>) old.get(0)).get("id")).longValue());
        assertEquals(1, ((Map<?, ?>) send(get(member), token(AccountType.USER, user), null, 200).get("data")).get("is_trainer_resigned"));

        jdbc.sql("update center_trainers set status = 'ON_LEAVE' where id = " + membership).update();
        send(get(mine + "/messages"), token(AccountType.TRAINER, trainer), null, 200);
        assertEquals(0, ((Map<?, ?>) send(get(member), token(AccountType.USER, user), null, 200).get("data")).get("is_trainer_resigned"));
    }

    Object blockedName() throws Exception {
        List<?> blocks = (List<?>) send(get("/api/trainer/blocks"), token(AccountType.TRAINER, trainer), null, 200).get("data");
        return ((Map<?, ?>) blocks.get(0)).get("name");
    }

    @Test
    void memberBlocksOnlyVisibleOrRelatedTrainers() throws Exception {
        String member = token(AccountType.USER, user);
        long elsewhere = center(code("E"));
        long unrelated = trainer(code("U"));
        join(elsewhere, unrelated, "ACTIVE");
        Object refused = send(post("/api/blocks"), member, "{\"trainer_id\":" + unrelated + "}", 403).get("message");
        assertEquals(refused, send(post("/api/blocks"), member, "{\"trainer_id\":999999999}", 403).get("message"));

        send(post("/api/blocks"), member, "{\"trainer_id\":" + trainer + "}", 200);

        // 지난 수업, 예약 신청, 대화. 지점을 나간 뒤(연결이 끊긴 명부)의 이력도 본다
        long left = insert("insert into center_users (center_id, withdrawn_user_id, name, contact, joined_on) values (" + elsewhere + ", " + user + ", '" + TAG + "', '" + CONTACT + "', '2026-01-02')");
        long taught = trainer(code("L"));
        long ticket = insert("insert into pt_tickets (center_id, center_user_id, trainer_id, name, type, lesson_count, lesson_minutes, price, started_on, expired_on) values (" + elsewhere + ", " + left + ", " + taught + ", 'PT', 'NORMAL', 10, 60, 1000, curdate() - interval 30 day, curdate() - interval 1 day)");
        jdbc.sql("insert into lessons (center_id, center_user_id, trainer_id, pt_ticket_id, round, status, scheduled_started_at, scheduled_ended_at) values (" + elsewhere + ", " + left + ", " + taught + ", " + ticket + ", 1, 'COMPLETED', now() - interval 9 day, now() - interval 9 day)").update();
        long booked = trainer(code("B"));
        jdbc.sql("insert into pt_bookings (center_id, center_user_id, trainer_id, product_name, lesson_minutes, status, scheduled_started_at, scheduled_ended_at) values (" + elsewhere + ", " + left + ", " + booked + ", 'PT', 60, 'REJECTED', now() - interval 9 day, now() - interval 9 day)").update();
        long talked = trainer(code("C"));
        jdbc.sql("insert into conversations (center_id, type, center_user_id, trainer_id) values (" + elsewhere + ", 'USER_TRAINER', " + left + ", " + talked + ")").update();
        for (long related : new long[] {taught, booked, talked}) {
            send(post("/api/blocks"), member, "{\"trainer_id\":" + related + "}", 200);
        }
    }

    @Test
    void restoredMemberUsesNewToken() throws Exception {
        String before = token(AccountType.USER, user);
        send(get("/api/users/me"), before, null, 200);
        Thread.sleep(1100);
        jdbc.sql("update users set deleted_at = :now where id = " + user).param("now", LocalDateTime.now(Dates.SEOUL)).update();
        String contact = "{\"contact\":\"" + CONTACT + "\"}";
        send(post("/api/contact-verifications"), null, contact, 200);
        Object verified = ((Map<?, ?>) send(post("/api/contact-verifications/verify"), null, "{\"contact\":\"" + CONTACT + "\",\"code\":\"123456\"}", 200).get("data")).get("verification_token");
        Map<?, ?> restored = (Map<?, ?>) send(post("/api/sign-in/restore").header("X-Verification-Token", verified), null, contact, 200).get("data");

        send(get("/api/users/me"), before, null, 401);
        send(post("/api/renew-token"), before, null, 401);
        send(get("/api/users/me"), (String) restored.get("token"), null, 200);
    }

    @Test
    void centerSearchMatchesCodeOnlyForRolesThatSeeIt() throws Exception {
        String codeOfCenter = jdbc.sql("select code from centers where id = " + center).query(String.class).single();
        long settlement = insert("insert into admins (email, password, name, role) values ('" + TAG + "s@t.kr', 'x', '" + TAG + "', 'SETTLEMENT')");
        long general = insert("insert into admins (email, password, name, role) values ('" + TAG + "g@t.kr', 'x', '" + TAG + "', 'GENERAL')");
        assertEquals(0, found(settlement, codeOfCenter));
        assertEquals(1, found(settlement, TAG));
        assertEquals(1, found(general, codeOfCenter));
        assertEquals(0, found(general, TAG + "-none"));
    }

    @Test
    void removedMemberNoLongerSeesTheCentersTrainers() throws Exception {
        String member = token(AccountType.USER, user);
        String[] urls = {"/api/trainers", "/api/trainers/" + trainer, "/api/trainers/" + trainer + "/reviews"};
        for (String url : urls) {
            send(get(url), member, null, 200);
        }
        jdbc.sql("update center_users set deleted_at = now() where id = " + centerUser).update();
        for (String url : urls) {
            assertEquals("선택한 헬스장이 없습니다.", send(get(url), member, null, 403).get("message"));
        }
        String block = "{\"trainer_id\":" + trainer + "}";
        send(post("/api/blocks"), member, block, 403);
        jdbc.sql("insert into conversations (center_id, type, center_user_id, trainer_id) values (" + center + ", 'USER_TRAINER', " + centerUser + ", " + trainer + ")").update();
        send(post("/api/blocks"), member, block, 200);
    }

    @Test
    void inquiriesAreDeletedByTheAssigneeOrSuperAdmin() throws Exception {
        long general = admin("a", "GENERAL");
        long other = admin("b", "GENERAL");
        long top = admin("c", "SUPER");
        long mine = inquiry(general);
        long others = inquiry(other);
        long unassigned = inquiry(null);
        String all = "select count(*) from inquiries where center_id = " + center;

        for (String ids : new String[] {"" + unassigned, mine + "," + others}) {
            assertEquals("배정된 담당자나 최고 관리자만 문의를 삭제할 수 있습니다.",
                    send(delete("/api/admin/inquiries"), token(AccountType.ADMIN, general), "{\"ids\":[" + ids + "]}", 403).get("message"));
        }
        assertEquals(3, count(all));
        send(delete("/api/admin/inquiries"), token(AccountType.ADMIN, general), "{\"ids\":[" + mine + "]}", 200);
        send(delete("/api/admin/inquiries"), token(AccountType.ADMIN, top), "{\"ids\":[" + others + "," + unassigned + "]}", 200);
        assertEquals(0, count(all));
    }

    long admin(String mail, String role) {
        return insert("insert into admins (email, password, name, role) values ('" + TAG + mail + "@t.kr', 'x', '" + TAG + "', '" + role + "')");
    }

    long inquiry(Long assignee) {
        return insert("insert into inquiries (center_id, center_user_id, type, title, description, assigned_admin_id) values ("
                + center + ", " + centerUser + ", 'ETC', '문의', '내용', " + assignee + ")");
    }

    int found(long admin, String word) throws Exception {
        return ((List<?>) send(get("/api/admin/centers?word=" + word), token(AccountType.ADMIN, admin), null, 200).get("data")).size();
    }
}
