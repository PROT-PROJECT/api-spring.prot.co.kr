package kr.co.prot.api.trainerapp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.test.web.servlet.MockMvc;
import kr.co.prot.api.auth.AccountType;
import kr.co.prot.api.auth.JwtIssuer;

/** 수업 자동 완료 기한은 수업일지가 회원에게 도착한 때부터 (PHP Lesson::booted, LessonJournal::booted) */
@SpringBootTest
@AutoConfigureMockMvc
class ConfirmDueAfterJournalTest {

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @Autowired JwtIssuer jwt;
    @Autowired kr.co.prot.api.scheduler.ScheduledCommands commands;

    long owner, center, trainer, member, user, ticket;
    String token;
    final String now = LocalDateTime.now(ZoneId.of("Asia/Seoul")).withNano(0).toString().replace('T', ' ');

    long insert(String sql, Map<String, Object> p) {
        var k = new GeneratedKeyHolder();
        var s = jdbc.sql(sql);
        for (var e : p.entrySet()) s = s.param(e.getKey(), e.getValue());
        s.update(k);
        return k.getKey().longValue();
    }

    @BeforeEach
    void fixture() {
        String u = "cd" + String.format("%08d", System.nanoTime() % 100000000L);
        user = insert("insert into users (name, contact, created_at, updated_at) values ('확인회원', :c, :n, :n)", Map.of("c", "0109" + u.substring(2, 9), "n", now));
        owner = insert("insert into owners (name, contact, email, password, created_at, updated_at) values ('대표', :c, :e, 'x', :n, :n)", Map.of("c", "0108" + u.substring(2, 9), "e", u + "@t.kr", "n", now));
        center = insert("insert into centers (owner_id, name, code, business_number, address, lesson_confirm_hours, created_at, updated_at) values (:o, '확인점', :c, :b, '서울', 48, :n, :n)", Map.of("o", owner, "c", u.substring(5), "b", u, "n", now));
        trainer = insert("insert into trainers (name, gender, trainer_code, contact, created_at, updated_at) values ('트레이너', 'MALE', :c, :t, :n, :n)", Map.of("c", u.substring(5), "t", "0107" + u.substring(2, 9), "n", now));
        jdbc.sql("insert into center_subscriptions (center_id, customer_key, is_exempt, status, created_at, updated_at) values (:c, :k, 1, 'ACTIVE', :n, :n)").param("c", center).param("k", "ck" + u).param("n", now).update();
        jdbc.sql("insert into center_trainers (center_id, trainer_id, status, joined_on, created_at, updated_at) values (:c, :t, 'ACTIVE', curdate(), :n, :n)").param("c", center).param("t", trainer).param("n", now).update();
        member = insert("insert into center_users (center_id, user_id, name, contact, joined_on, created_at, updated_at) values (:c, :u, '회원', '01011112222', curdate(), :n, :n)", Map.of("c", center, "u", user, "n", now));
        ticket = insert("insert into pt_tickets (center_id, center_user_id, trainer_id, name, type, lesson_count, lesson_minutes, price, started_on, expired_on, created_at, updated_at) values (:c, :m, :t, '10회', 'PAID', 10, 60, 1000, curdate(), date_add(curdate(), interval 30 day), :n, :n)", Map.of("c", center, "m", member, "t", trainer, "n", now));
        token = jwt.issue(AccountType.TRAINER, trainer, "http://x/");
    }

    @AfterEach
    void clean() {
        jdbc.sql("delete from notifications where account_type = 'user' and account_id = :u").param("u", user).update();
        jdbc.sql("delete from messages where lesson_id in (select id from lessons where center_id = :c)").param("c", center).update();
        jdbc.sql("delete from lesson_journals where lesson_id in (select id from lessons where center_id = :c)").param("c", center).update();
        jdbc.sql("delete from conversations where center_id = :c").param("c", center).update();
        jdbc.sql("delete from lessons where center_id = :c").param("c", center).update();
        jdbc.sql("delete from pt_tickets where center_id = :c").param("c", center).update();
        jdbc.sql("delete from center_users where center_id = :c").param("c", center).update();
        jdbc.sql("delete from center_trainers where center_id = :c").param("c", center).update();
        jdbc.sql("delete from center_subscriptions where center_id = :c").param("c", center).update();
        jdbc.sql("delete from centers where id = :c").param("c", center).update();
        jdbc.sql("delete from trainers where id = :t").param("t", trainer).update();
        jdbc.sql("delete from owners where id = :o").param("o", owner).update();
        jdbc.sql("delete from users where id = :u").param("u", user).update();
    }

    long lesson(String status, String confirm) {
        return insert("insert into lessons (center_id, center_user_id, trainer_id, pt_ticket_id, round, scheduled_started_at, scheduled_ended_at, started_at, status, member_confirm_status, member_confirm_requested_at, created_at, updated_at) "
                + "values (:c, :m, :t, :k, 1, date_sub(:n, interval 1 hour), :n, date_sub(:n, interval 1 hour), :s, :cs, :cr, :n, :n)",
                new java.util.HashMap<>(Map.of("c", center, "m", member, "t", trainer, "k", ticket, "n", now, "s", status)) {{ put("cs", confirm); put("cr", confirm == null ? null : now); }});
    }

    void journal(long lessonId, String writtenAt) {
        jdbc.sql("insert into lesson_journals (lesson_id, review, saved_at, written_at, created_at, updated_at) values (:l, '일지', :n, :w, :n, :n)").param("l", lessonId).param("n", now).param("w", writtenAt).update();
    }

    // 문자열로 읽는다 (JVM, DB, 연결 시간대가 달라도 저장된 값 그대로)
    LocalDateTime due(long lessonId) {
        String v = jdbc.sql("select cast(member_confirm_due_at as char) from lessons where id = :l").param("l", lessonId).query(String.class).optional().orElse(null);
        return v == null ? null : LocalDateTime.parse(v.replace(' ', 'T'));
    }

    void end(long lessonId) throws Exception {
        mvc.perform(patch("/api/trainer/lessons/" + lessonId + "/end").header("Authorization", "Bearer " + token).header("X-Real-IP", "10.9.9.1").header("X-Center-Id", String.valueOf(center))).andDo(r -> assertEquals(200, r.getResponse().getStatus(), r.getResponse().getContentAsString()));
    }

    void send(long lessonId) throws Exception {
        mvc.perform(post("/api/trainer/lessons/" + lessonId + "/journal/send").header("Authorization", "Bearer " + token).header("X-Real-IP", "10.9.9.1").header("X-Center-Id", String.valueOf(center))).andDo(r -> assertEquals(200, r.getResponse().getStatus(), r.getResponse().getContentAsString()));
    }

    @Test
    void endWithoutJournalLeavesDueEmpty() throws Exception {
        long l = lesson("IN_PROGRESS", null);
        end(l);
        assertEquals("PENDING", jdbc.sql("select member_confirm_status from lessons where id = :l").param("l", l).query(String.class).single());
        assertNull(due(l));
    }

    @Test
    void endWithDraftOnlyJournalLeavesDueEmpty() throws Exception {
        long l = lesson("IN_PROGRESS", null);
        journal(l, null);
        end(l);
        assertNull(due(l));
    }

    @Test
    void endWithSentJournalSetsDueFromCenterHours() throws Exception {
        long l = lesson("IN_PROGRESS", null);
        journal(l, now);
        end(l);
        LocalDateTime d = due(l);
        assertNotNull(d);
        long hours = java.time.Duration.between(LocalDateTime.now(ZoneId.of("Asia/Seoul")), d).toHours();
        assertEquals(47, hours);   // 센터 기한 48시간, 몇 초 지났으니 내림
    }

    @Test
    void sendingJournalStartsDueOfPendingLesson() throws Exception {
        long l = lesson("COMPLETED", "PENDING");
        journal(l, null);
        send(l);
        assertNotNull(due(l));
    }

    @Test
    void sendingJournalKeepsExistingDue() throws Exception {
        long l = lesson("COMPLETED", "PENDING");
        jdbc.sql("update lessons set member_confirm_due_at = '2030-01-01 00:00:00' where id = :l").param("l", l).update();
        journal(l, null);
        send(l);
        assertEquals(LocalDateTime.of(2030, 1, 1, 0, 0), due(l));
    }

    @Test
    void sendingJournalDoesNotTouchLessonsWithoutPendingConfirm() throws Exception {
        for (String cs : new String[] {null, "CONFIRMED", "AUTO_CONFIRMED"}) {
            long l = lesson("COMPLETED", cs);
            journal(l, null);
            send(l);
            assertNull(due(l), String.valueOf(cs));
        }
    }

    // PHP lessons:auto-confirm (api#41): 자동 완료 때 auto_confirmed_at 도 채운다 (이의 제기가 이 시각을 기준으로 한다)
    @Test
    void autoConfirmFillsAutoConfirmedAt() {
        long due = lesson("COMPLETED", "PENDING");
        long notDue = lesson("COMPLETED", "PENDING");
        jdbc.sql("update lessons set member_confirm_due_at = date_sub(:n, interval 1 minute) where id = :l").param("n", now).param("l", due).update();
        jdbc.sql("update lessons set member_confirm_due_at = date_add(:n, interval 1 hour) where id = :l").param("n", now).param("l", notDue).update();
        commands.autoConfirmLessons();
        Map<String, Object> row = jdbc.sql("select member_confirm_status s, auto_confirmed_at a, member_confirm_resolved_at r from lessons where id = :l").param("l", due).query().singleRow();
        assertEquals("AUTO_CONFIRMED", row.get("s"));
        assertNotNull(row.get("a"));
        assertEquals(row.get("r"), row.get("a"));
        Map<String, Object> other = jdbc.sql("select member_confirm_status s, auto_confirmed_at a from lessons where id = :l").param("l", notDue).query().singleRow();
        assertEquals("PENDING", other.get("s"));
        assertNull(other.get("a"));
    }
}
