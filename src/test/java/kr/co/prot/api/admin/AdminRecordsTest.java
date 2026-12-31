package kr.co.prot.api.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.util.List;
import kr.co.prot.api.auth.AccountType;
import kr.co.prot.api.auth.JwtIssuer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** 관리자 로그인·계정 변경 기록, 관리자가 비공개한 후기는 트레이너가 다시 공개하지 못한다 */
@SpringBootTest
@AutoConfigureMockMvc
class AdminRecordsTest {

    static final String TAG = "admin-records-test";

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @Autowired JwtIssuer jwt;

    long admin, target, owner, center, trainer, member, lesson, review;
    String email;

    long insert(String sql) {
        jdbc.sql(sql).update();
        return jdbc.sql("select last_insert_id()").query(Long.class).single();
    }

    long admin(String email, String role) {
        jdbc.sql("insert into admins (email, password, name, role, created_at, updated_at) values (:e, :p, '기록', :r, now(), now())")
                .param("e", email).param("p", "$2y$" + new BCryptPasswordEncoder(4).encode("Passw0rd!12").substring(4)).param("r", role).update();
        return jdbc.sql("select id from admins where email = :e").param("e", email).query(Long.class).single();
    }

    @BeforeEach
    void seed() {
        String u = String.format("%08d", System.nanoTime() % 100000000L);
        email = "records" + u + "@t.kr";
        admin = admin(email, "SUPER");
        target = admin("target" + u + "@t.kr", "GENERAL");
        owner = insert("insert into owners (name, contact, email, password) values ('" + TAG + "', '01000007711', '" + TAG + u + "@t.kr', 'x')");
        center = insert("insert into centers (owner_id, name, code, business_number, address) values (" + owner + ", '" + TAG + "', 'W" + u.substring(4) + "', '9999999771', '서울')");
        trainer = insert("insert into trainers (name, contact, trainer_code) values ('" + TAG + "', '0108" + u.substring(1) + "', 'W" + u.substring(4) + "')");
        member = insert("insert into center_users (center_id, name, contact, joined_on) values (" + center + ", '후기 회원', '01099887711', '2026-01-02')");
        long ticket = insert("insert into pt_tickets (center_id, center_user_id, trainer_id, name, type, lesson_count, lesson_minutes, price, started_on, expired_on) values (" + center + ", " + member + ", " + trainer + ", 'PT 10회', 'NORMAL', 10, 50, 500000, '2026-01-02', '2026-04-01')");
        lesson = insert("insert into lessons (center_id, center_user_id, trainer_id, pt_ticket_id, round, scheduled_started_at, scheduled_ended_at, status) values (" + center + ", " + member + ", " + trainer + ", " + ticket + ", 1, '2026-01-05 10:00:00', '2026-01-05 11:00:00', 'COMPLETED')");
        review = insert("insert into reviews (center_id, center_user_id, trainer_id, lesson_id, content) values (" + center + ", " + member + ", " + trainer + ", " + lesson + ", '후기')");
    }

    @AfterEach
    void clean() {
        jdbc.sql("delete from admin_activity_logs where admin_id in (:a)").param("a", List.of(admin, target)).update();
        for (String t : List.of("reviews", "lessons", "pt_tickets", "center_users")) {
            jdbc.sql("delete from " + t + " where center_id = :c").param("c", center).update();
        }
        jdbc.sql("delete from centers where id = :c").param("c", center).update();
        jdbc.sql("delete from trainers where id = :t").param("t", trainer).update();
        jdbc.sql("delete from owners where id = :o").param("o", owner).update();
        jdbc.sql("delete from admins where id in (:a)").param("a", List.of(admin, target)).update();
    }

    int call(MockHttpServletRequestBuilder request, AccountType type, Long id, String body) throws Exception {
        if (type != null) {
            request = request.header("Authorization", "Bearer " + jwt.issue(type, id, "http://x/"));
        }
        return mvc.perform(request.contentType("application/json").content(body).header("X-Center-Id", center).header("X-Real-IP", "10.9.7.1")).andReturn().getResponse().getStatus();
    }

    @Test
    void signInAndRoleChangeAreRecorded() throws Exception {
        assertEquals(200, call(post("/api/admin/login"), null, null, "{\"email\":\"" + email + "\",\"password\":\"Passw0rd!12\"}"));
        assertEquals(200, call(patch("/api/admin/admins/" + target), AccountType.ADMIN, admin, "{\"name\":\"기록\",\"role\":\"SETTLEMENT\"}"));
        assertEquals(List.of("SIGN_IN", "ROLE_CHANGED"), jdbc.sql("select action from admin_activity_logs where admin_id = :a order by id").param("a", admin).query(String.class).list());
    }

    @Test
    void trainerCannotRepublishAReviewHiddenByAnAdmin() throws Exception {
        assertEquals(200, call(patch("/api/admin/update"), AccountType.ADMIN, admin, "{\"model_url\":\"/reviews/" + review + "\",\"is_private\":true}"));
        String path = "/api/trainer/reviews/" + review + "/private";
        assertEquals(403, call(patch(path), AccountType.TRAINER, trainer, "{\"is_private\":false}"));
        assertEquals(200, call(patch("/api/admin/update"), AccountType.ADMIN, admin, "{\"model_url\":\"/reviews/" + review + "\",\"is_private\":false}"));
        assertEquals(200, call(patch(path), AccountType.TRAINER, trainer, "{\"is_private\":true}"));
        assertEquals(200, call(patch(path), AccountType.TRAINER, trainer, "{\"is_private\":false}"));
    }

    @Test
    void anAdminCanConfirmAReviewTheTrainerAlreadyHid() throws Exception {
        String path = "/api/trainer/reviews/" + review + "/private";
        assertEquals(200, call(patch(path), AccountType.TRAINER, trainer, "{\"is_private\":true}"));
        // 목록 토글로 켜도 관리자 비공개가 된다
        assertEquals(200, call(patch("/api/admin/update"), AccountType.ADMIN, admin, "{\"model_url\":\"/reviews/" + review + "\",\"is_private\":1}"));
        assertEquals(403, call(patch(path), AccountType.TRAINER, trainer, "{\"is_private\":false}"));
        jdbc.sql("update reviews set hidden_by_admin = 0 where id = :r").param("r", review).update();
        assertEquals(200, call(patch("/api/admin/reviews/" + review), AccountType.ADMIN, admin, "{\"hidden_by_admin\":1}"));
        assertEquals(403, call(patch(path), AccountType.TRAINER, trainer, "{\"is_private\":false}"));
        assertEquals("후기", jdbc.sql("select content from reviews where id = :r").param("r", review).query(String.class).single());
    }

    @Test
    void onlyOpeningTheDetailScreenMarksAReportAsChecked() throws Exception {
        long user = insert("insert into users (name, contact) values ('" + TAG + "', '01000007712')");
        long conversation = insert("insert into conversations (type, center_id, center_user_id, trainer_id, assigned_admin_id) values ('USER_TRAINER', " + center + ", " + member + ", " + trainer + ", " + admin + ")");
        insert("insert into conversation_reports (conversation_id, user_id, reason, created_at, updated_at) values (" + conversation + ", " + user + ", 'SPAM', now(), now())");
        String checked = "select count(*) from conversation_reports where conversation_id = " + conversation + " and first_checked_at is not null";
        assertEquals(200, call(get("/api/admin/conversations/" + conversation), AccountType.ADMIN, admin, ""));
        assertEquals(0, jdbc.sql(checked).query(Integer.class).single());
        assertEquals(200, call(get("/api/admin/conversations/" + conversation + "?opened=1"), AccountType.ADMIN, admin, ""));
        assertEquals(1, jdbc.sql(checked).query(Integer.class).single());
        for (String table : List.of("conversation_reports", "conversations")) {
            jdbc.sql("delete from " + table + " where " + (table.equals("conversations") ? "id" : "conversation_id") + " = " + conversation).update();
        }
        jdbc.sql("delete from users where id = " + user).update();
    }
}
