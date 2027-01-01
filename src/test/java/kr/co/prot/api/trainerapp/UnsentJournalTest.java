package kr.co.prot.api.trainerapp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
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
import tools.jackson.databind.json.JsonMapper;

/** 트레이너 일정의 일지 미발송 건수: 끝났는데 보내지 않은 수업만 센다. 스키마는 contract/ci/schema.sql */
@SpringBootTest
@AutoConfigureMockMvc
class UnsentJournalTest {

    static final JsonMapper JSON = JsonMapper.builder().build();
    static final String TAG = "uj-test";

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @Autowired JwtIssuer jwt;

    long trainer;
    long center;
    long member;
    long ticket;

    long insert(String sql) {
        jdbc.sql(sql).update();
        return jdbc.sql("select last_insert_id()").query(Long.class).single();
    }

    long lesson(int hour, String status) {
        return insert("insert into lessons (center_id, center_user_id, trainer_id, pt_ticket_id, round, status, scheduled_started_at, scheduled_ended_at, created_at, updated_at) values ("
                + center + ", " + member + ", " + trainer + ", " + ticket + ", 1, '" + status + "', '2027-01-06 " + hour + ":00:00', '2027-01-06 " + hour + ":50:00', now(), now())");
    }

    void journal(long lesson, boolean sent) {
        jdbc.sql("insert into lesson_journals (lesson_id, saved_at, written_at, created_at, updated_at) values (" + lesson + ", now(), " + (sent ? "now()" : "null") + ", now(), now())").update();
    }

    @BeforeEach
    void seed() {
        clean();
        long owner = insert("insert into owners (contact, email, name, password, created_at, updated_at) values ('0100000" + (int) (Math.random() * 9000 + 1000) + "', '" + TAG + System.nanoTime() + "@t.kr', '" + TAG + "', 'x', now(), now())");
        center = insert("insert into centers (address, business_number, code, name, owner_id, created_at, updated_at) values ('주소', '1', 'J" + System.nanoTime() % 10000 + "', '" + TAG + "', " + owner + ", now(), now())");
        jdbc.sql("insert into center_subscriptions (center_id, customer_key, is_exempt, status, created_at, updated_at) values (" + center + ", '" + UUID.randomUUID() + "', 1, 'PENDING', now(), now())").update();
        trainer = insert("insert into trainers (gender, name, trainer_code, created_at, updated_at) values ('M', '" + TAG + "', 'K" + System.nanoTime() % 10000 + "', now(), now())");
        jdbc.sql("insert into center_trainers (center_id, trainer_id, status, joined_on, created_at, updated_at) values (" + center + ", " + trainer + ", 'WORKING', curdate(), now(), now())").update();
        member = insert("insert into center_users (center_id, name, contact, joined_on, created_at, updated_at) values (" + center + ", '" + TAG + "', '010', curdate(), now(), now())");
        ticket = insert("insert into pt_tickets (center_id, center_user_id, trainer_id, name, type, lesson_count, lesson_minutes, price, started_on, expired_on, created_at, updated_at) values (" + center + ", " + member + ", " + trainer + ", 'PT', 'PAID', 10, 50, 0, '2027-01-01', '2027-03-01', now(), now())");
    }

    @AfterEach
    void clean() {
        String centers = " (select id from centers where name = '" + TAG + "')";
        jdbc.sql("delete from lesson_journals where lesson_id in (select id from lessons where center_id in" + centers + ")").update();
        for (String table : List.of("lessons", "pt_tickets", "center_users", "center_trainers", "center_subscriptions")) {
            jdbc.sql("delete from " + table + " where center_id in" + centers).update();
        }
        jdbc.sql("delete from trainers where name = '" + TAG + "'").update();
        jdbc.sql("delete from centers where name = '" + TAG + "'").update();
        jdbc.sql("delete from owners where name = '" + TAG + "'").update();
    }

    @Test
    void countsOnlyCompletedLessonsWithoutASentJournal() throws Exception {
        lesson(10, "COMPLETED"); // 미작성
        journal(lesson(11, "COMPLETED"), false); // 저장만
        journal(lesson(12, "COMPLETED"), true); // 발송
        lesson(13, "SCHEDULED");
        lesson(14, "CANCELED");

        var res = mvc.perform(get("/api/trainer/lessons?unsent_from=2027-01-01&unsent_to=2027-01-07")
                .header("Authorization", "Bearer " + jwt.issue(AccountType.TRAINER, trainer, "http://x/")).header("X-Real-IP", "10.6.6.1").header("X-Center-Id", center)).andReturn().getResponse();
        String body = res.getContentAsString(StandardCharsets.UTF_8);
        assertEquals(200, res.getStatus(), body);
        assertEquals(Map.of("2027-01-06", 2), JSON.readValue(body, Map.class).get("unsent"), body);
    }
}
