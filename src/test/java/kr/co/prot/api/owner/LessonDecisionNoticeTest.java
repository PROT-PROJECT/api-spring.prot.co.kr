package kr.co.prot.api.owner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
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

/** 대표가 '받지 않았다'는 수업을 판정하면 회원과 트레이너에게 결과가 간다 (Spring 전용). PATCH /api/owner/lessons/{id}/confirmation */
@SpringBootTest
@AutoConfigureMockMvc
class LessonDecisionNoticeTest {

    static final String TAG = "dec-test";

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @Autowired JwtIssuer jwt;

    long owner, center, trainer, user, member, ticket;

    long insert(String sql) {
        jdbc.sql(sql).update();
        return jdbc.sql("select last_insert_id()").query(Long.class).single();
    }

    @BeforeEach
    void seed() {
        String u = String.format("%08d", System.nanoTime() % 100000000L);
        user = insert("insert into users (name, contact) values ('" + TAG + "', '0109" + u.substring(1) + "')");
        owner = insert("insert into owners (name, contact, email, password) values ('" + TAG + "', '01000003333', '" + TAG + u + "@t.kr', 'x')");
        center = insert("insert into centers (owner_id, name, code, business_number, address) values (" + owner + ", '" + TAG + "', 'D" + u.substring(4) + "', '1234567890', '서울')");
        jdbc.sql("update owners set center_id = :c where id = :o").param("c", center).param("o", owner).update();
        jdbc.sql("insert into center_subscriptions (center_id, customer_key, is_exempt, status) values (:c, :k, 1, 'PENDING')").param("c", center).param("k", TAG + u).update();
        trainer = insert("insert into trainers (name, contact, trainer_code) values ('" + TAG + "', '0107" + u.substring(1) + "', 'D" + u.substring(4) + "')");
        member = insert("insert into center_users (center_id, user_id, name, contact, joined_on) values (" + center + ", " + user + ", '김회원', '01012345678', curdate())");
        ticket = insert("insert into pt_tickets (center_id, center_user_id, trainer_id, name, type, lesson_count, lesson_minutes, price, started_on, expired_on) values ("
                + center + ", " + member + ", " + trainer + ", '10회', 'NORMAL', 10, 50, 1000, curdate(), curdate())");
    }

    @AfterEach
    void clean() {
        jdbc.sql("delete from notifications where (account_type = 'user' and account_id = :u) or (account_type = 'trainer' and account_id = :t)").param("u", user).param("t", trainer).update();
        for (String t : List.of("lessons", "pt_tickets", "center_users", "center_subscriptions")) {
            jdbc.sql("delete from " + t + " where center_id = :c").param("c", center).update();
        }
        jdbc.sql("update owners set center_id = null where id = :o").param("o", owner).update();
        jdbc.sql("delete from centers where id = :c").param("c", center).update();
        jdbc.sql("delete from trainers where id = :t").param("t", trainer).update();
        jdbc.sql("delete from owners where id = :o").param("o", owner).update();
        jdbc.sql("delete from users where id = :u").param("u", user).update();
    }

    void decide(int deducted) throws Exception {
        long lesson = insert("insert into lessons (center_id, center_user_id, trainer_id, pt_ticket_id, round, scheduled_started_at, scheduled_ended_at, status, member_confirm_status) values ("
                + center + ", " + member + ", " + trainer + ", " + ticket + ", 1, '2026-03-05 10:00:00', '2026-03-05 11:00:00', 'COMPLETED', 'DISPUTED')");
        var res = mvc.perform(patch("/api/owner/lessons/" + lesson + "/confirmation").contentType("application/json").content("{\"is_deducted\":" + deducted + "}")
                .header("Authorization", "Bearer " + jwt.issue(AccountType.OWNER, owner, "http://x/")).header("X-Real-IP", "10.9.7.1")).andReturn().getResponse();
        assertEquals(200, res.getStatus(), res.getContentAsString(StandardCharsets.UTF_8));
    }

    List<Map<String, Object>> notices(String accountType, long id) {
        return jdbc.sql("select type, message from notifications where account_type = :a and account_id = :i order by id").param("a", accountType).param("i", id).query().listOfRows();
    }

    @Test
    void bothOutcomesReachMemberAndTrainer() throws Exception {
        decide(1);
        decide(0);
        String done = "3월 5일 수업은 확인 결과 완료로 처리됐어요 (PT 1회 차감)";
        String returned = "3월 5일 수업은 확인 결과 미진행으로 처리됐어요 (PT 1회 복구)";
        assertEquals(List.of(Map.of("type", "LESSON_ENDED", "message", done), Map.of("type", "LESSON_RESTORED", "message", returned)), notices("user", user));
        assertEquals(List.of(Map.of("type", "LESSON_CONFIRM_DISPUTED", "message", done), Map.of("type", "LESSON_CONFIRM_DISPUTED", "message", returned)), notices("trainer", trainer));
    }

    @Test
    void memberWithoutAppAccountOnlyTrainerHears() throws Exception {
        jdbc.sql("update center_users set user_id = null where id = :id").param("id", member).update();
        decide(1);
        assertEquals(List.of(), notices("user", user));
        assertEquals(1, notices("trainer", trainer).size());
    }
}
