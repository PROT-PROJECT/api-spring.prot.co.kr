package kr.co.prot.api.lesson;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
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

/** 자동 완료된 수업은 언제든 받지 않았다고 이의를 낼 수 있다 (Spring 전용). PATCH /api/lessons/{id}/confirmation, GET /api/lesson-confirmations?auto=1 */
@SpringBootTest
@AutoConfigureMockMvc
class DisputeAfterAutoConfirmTest {

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @Autowired JwtIssuer jwt;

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
        token = jwt.issue(AccountType.USER, user, "http://x/");
    }

    @AfterEach
    void clean() {
        jdbc.sql("delete from notifications where (account_type = 'user' and account_id = :u) or (account_type = 'trainer' and account_id = :t) or (account_type = 'owner' and account_id = :o)").param("u", user).param("t", trainer).param("o", owner).update();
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

    long lesson(String confirm, LocalDateTime resolved) {
        return insert("insert into lessons (center_id, center_user_id, trainer_id, pt_ticket_id, round, scheduled_started_at, scheduled_ended_at, started_at, ended_at, status, member_confirm_status, member_confirm_requested_at, member_confirm_resolved_at, created_at, updated_at) "
                + "values (:c, :m, :t, :k, 1, date_sub(:n, interval 9 day), date_sub(:n, interval 9 day), date_sub(:n, interval 9 day), date_sub(:n, interval 9 day), 'COMPLETED', :cs, date_sub(:n, interval 9 day), :r, :n, :n)",
                new java.util.HashMap<>(Map.of("c", center, "m", member, "t", trainer, "k", ticket, "n", now)) {{ put("cs", confirm); put("r", resolved == null ? null : resolved.toString().replace('T', ' ')); }});
    }

    /** DB 에서 읽은 DATETIME 글자와 같은 모양. LocalDateTime.toString 은 초가 0 이면 초를 빼서 "08:49" 가 되므로 쓰지 않는다 */
    static String ts(LocalDateTime t) {
        return t.format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
    }

    static LocalDateTime seoulNow() {
        return LocalDateTime.now(ZoneId.of("Asia/Seoul")).withNano(0);
    }

    org.springframework.test.web.servlet.ResultActions dispute(long lessonId, String isReceived, String bearerToken) throws Exception {
        return mvc.perform(patch("/api/lessons/" + lessonId + "/confirmation").contentType("application/json").content("{\"is_received\":" + isReceived + "}")
                .header("Authorization", "Bearer " + bearerToken).header("X-Real-IP", "10.9.6.1"));
    }

    String row(long lessonId, String col) {
        return jdbc.sql("select cast(" + col + " as char) from lessons where id = :l").param("l", lessonId).query(String.class).optional().orElse(null);
    }

    long notifications(String type, String doc) {
        return jdbc.sql("select count(*) from notifications where type = :t").param("t", type).query(Long.class).single();
    }

    @Test
    void autoConfirmedLessonCanBeDisputedWithin7DaysKeepingOriginalTime() throws Exception {
        LocalDateTime auto = seoulNow().minusDays(1);
        long l = lesson("AUTO_CONFIRMED", auto);
        dispute(l, "0", token).andExpect(status().isOk()).andExpect(jsonPath("$.data.member_confirm_status").value("DISPUTED"));
        assertEquals("DISPUTED", row(l, "member_confirm_status"));
        assertEquals(ts(auto), row(l, "auto_confirmed_at"));   // 원래 자동 완료 시점
        assertEquals(true, LocalDateTime.parse(row(l, "member_confirm_resolved_at").replace(' ', 'T')).isAfter(auto.plusHours(23)));   // 이의 시각으로 바뀜
        assertEquals(1, jdbc.sql("select count(*) from notifications where account_type = 'trainer' and account_id = :t and type = 'LESSON_CONFIRM_DISPUTED'").param("t", trainer).query(Long.class).single());
        assertEquals(1, jdbc.sql("select count(*) from notifications where account_type = 'owner' and account_id = :o and type = 'OWNER_LESSON_DISPUTED'").param("o", owner).query(Long.class).single());
        // 이미 이의를 냈다
        dispute(l, "0", token).andExpect(status().isForbidden());
    }

    @Test
    void noTimeLimitHoweverOldTheAutoConfirmIs() throws Exception {
        for (int days : new int[] {7, 8, 400}) {
            LocalDateTime auto = seoulNow().minusDays(days);   // 한 번만 읽는다 (다시 읽으면 분이 바뀌는 순간에 값이 달라진다)
            long l = lesson("AUTO_CONFIRMED", auto);
            dispute(l, "0", token).andExpect(status().isOk());
            assertEquals("DISPUTED", row(l, "member_confirm_status"));
            assertEquals(ts(auto), row(l, "auto_confirmed_at"));
        }
    }

    @Test
    void receivedAnswerAfterAutoConfirmStaysRejected() throws Exception {
        long l = lesson("AUTO_CONFIRMED", seoulNow().minusDays(1));
        String body = dispute(l, "1", token).andExpect(status().isForbidden()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertEquals(true, body.contains("이미 처리한 수업입니다."));
        assertEquals("AUTO_CONFIRMED", row(l, "member_confirm_status"));
    }

    @Test
    void alreadyAnsweredOrNeverRequestedLessonsAreRejected() throws Exception {
        for (String cs : new String[] {"CONFIRMED", "DISPUTED", null}) {   // 트레이너가 직접 확인해 회원 확인 요청이 없는 수업(null)도 같다
            long l = lesson(cs, cs == null ? null : seoulNow().minusDays(1));
            String body = dispute(l, "0", token).andExpect(status().isForbidden()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
            assertEquals(true, body.contains("이미 처리한 수업입니다."), String.valueOf(cs));
            assertEquals(cs, row(l, "member_confirm_status"));
            assertNull(row(l, "auto_confirmed_at"));
        }
    }

    @Test
    void othersLessonCannotBeDisputed() throws Exception {
        long l = lesson("AUTO_CONFIRMED", seoulNow().minusDays(1));
        long other = insert("insert into users (name, contact, created_at, updated_at) values ('다른', :c, :n, :n)", Map.of("c", "0105" + String.format("%07d", System.nanoTime() % 10000000L), "n", now));
        try {
            String body = dispute(l, "0", jwt.issue(AccountType.USER, other, "http://x/")).andExpect(status().isForbidden()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
            assertEquals(true, body.contains("내 수업만 확인할 수 있습니다."));
            assertEquals("AUTO_CONFIRMED", row(l, "member_confirm_status"));
        } finally {
            jdbc.sql("delete from users where id = :u").param("u", other).update();
        }
    }

    @Test
    void autoListShowsAllMyAutoConfirmedLessonsNewestFirst() throws Exception {
        long old = lesson("AUTO_CONFIRMED", seoulNow().minusDays(80));
        long a = lesson("AUTO_CONFIRMED", seoulNow().minusDays(3));
        long b = lesson("AUTO_CONFIRMED", seoulNow().minusDays(1));
        long pending = lesson("PENDING", null);
        long confirmed = lesson("CONFIRMED", seoulNow().minusDays(1));
        mvc.perform(get("/api/lesson-confirmations").queryParam("auto", "1").header("Authorization", "Bearer " + token).header("X-Real-IP", "10.9.6.2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(3))
                .andExpect(jsonPath("$.data[0].id").value(b))
                .andExpect(jsonPath("$.data[1].id").value(a))
                .andExpect(jsonPath("$.data[2].id").value(old))
                .andExpect(jsonPath("$.data[0].member_confirm_status").value("AUTO_CONFIRMED"))
                .andExpect(jsonPath("$.data[0].trainer").exists())
                .andExpect(jsonPath("$.data[0].journal").doesNotExist());
        // 기존 목록은 그대로: 확인 대기만
        mvc.perform(get("/api/lesson-confirmations").header("Authorization", "Bearer " + token).header("X-Real-IP", "10.9.6.2"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.length()").value(1)).andExpect(jsonPath("$.data[0].id").value(pending));
                ;
        // 다른 회원에게는 안 보인다
        long other = insert("insert into users (name, contact, created_at, updated_at) values ('다른', :c, :n, :n)", Map.of("c", "0105" + String.format("%07d", System.nanoTime() % 10000000L), "n", now));
        try {
            mvc.perform(get("/api/lesson-confirmations").queryParam("auto", "1").header("Authorization", "Bearer " + jwt.issue(AccountType.USER, other, "http://x/")).header("X-Real-IP", "10.9.6.2"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.length()").value(0));
        } finally {
            jdbc.sql("delete from users where id = :u").param("u", other).update();
        }
    }
}
