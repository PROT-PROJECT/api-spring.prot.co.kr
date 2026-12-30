package kr.co.prot.api.checkin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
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

/** 출석 목록의 상세: 그날 끝낸 운동의 루틴 이름과 운동 목록 */
@SpringBootTest
@AutoConfigureMockMvc
class CheckInDetailTest {

    static final String TAG = "checkin-detail-test";
    static final AtomicInteger IP = new AtomicInteger(1);

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @Autowired JwtIssuer jwt;

    long owner, center, user, centerUser, trainer, exercise;
    final String now = LocalDateTime.now().withNano(0).toString().replace('T', ' ');
    final LocalDate today = LocalDate.now();

    long insert(String sql) {
        jdbc.sql(sql).update();
        return jdbc.sql("select last_insert_id()").query(Long.class).single();
    }

    @BeforeEach
    void seed() {
        owner = insert("insert into owners (name, contact, email, password) values ('" + TAG + "', '01000008888', '" + TAG + "@x.kr', 'x')");
        String code;
        do {
            code = "W" + String.format("%04d", java.util.concurrent.ThreadLocalRandom.current().nextInt(10000));
        } while (jdbc.sql("select count(*) from centers where code = :c").param("c", code).query(Long.class).single() > 0);
        center = insert("insert into centers (owner_id, name, code, business_number, address) values (" + owner + ", '" + TAG + "', '" + code + "', '8888888888', '서울')");
        jdbc.sql("insert into center_subscriptions (center_id, customer_key, is_exempt, status) values (:c, :k, 1, 'PENDING')").param("c", center).param("k", TAG + System.nanoTime()).update();
        user = insert("insert into users (name, contact, center_id, created_at, updated_at) values ('" + TAG + "', '01099990088', " + center + ", '" + now + "', '" + now + "')");
        centerUser = insert("insert into center_users (center_id, user_id, name, contact, joined_on, linked_at, created_at, updated_at) values (" + center + ", " + user + ", '회원', '01099990088', '2026-01-01', '" + now + "', '" + now + "', '" + now + "')");
        trainer = insert("insert into trainers (name, contact, trainer_code) values ('" + TAG + "', '01000008889', 'Y9996')");
        exercise = insert("insert into exercises (name, part, created_at, updated_at) values ('" + TAG + "벤치', 'CHEST', '" + now + "', '" + now + "')");
    }

    @AfterEach
    void clean() {
        jdbc.sql("delete from workout_sets where workout_id in (select id from workouts where center_id = :c)").param("c", center).update();
        for (String t : List.of("workouts", "routines", "check_ins", "center_users", "center_subscriptions")) {
            jdbc.sql("delete from " + t + " where center_id = :c").param("c", center).update();
        }
        jdbc.sql("delete from exercises where id = :e").param("e", exercise).update();
        jdbc.sql("delete from trainers where id = :t").param("t", trainer).update();
        jdbc.sql("delete from users where id = :u").param("u", user).update();
        jdbc.sql("delete from centers where id = :c").param("c", center).update();
        jdbc.sql("delete from owners where id = :o").param("o", owner).update();
    }

    @Test
    void checkInListCarriesTheRoutineAndExercisesOfThatDay() throws Exception {
        LocalDate other = today.minusDays(3);
        jdbc.sql("insert into check_ins (center_id, center_user_id, checked_in_at, checked_in_on) values (:c, :m, :a, :d)").param("c", center).param("m", centerUser).param("a", today + " 09:00:00").param("d", today.toString()).update();
        jdbc.sql("insert into check_ins (center_id, center_user_id, checked_in_at, checked_in_on) values (:c, :m, :a, :d)").param("c", center).param("m", centerUser).param("a", other + " 09:00:00").param("d", other.toString()).update();
        long routine = insert("insert into routines (center_id, center_user_id, trainer_id, title) values (" + center + ", " + centerUser + ", " + trainer + ", '전신 순환 루틴')");
        long workout = insert("insert into workouts (center_id, center_user_id, routine_id, started_at, ended_at) values (" + center + ", " + centerUser + ", " + routine + ", '" + today + " 09:10:00', '" + today + " 10:00:00')");
        jdbc.sql("insert into workout_sets (workout_id, exercise_id, weight, reps) values (:w, :e, 50.0, 10)").param("w", workout).param("e", exercise).update();
        jdbc.sql("insert into workout_sets (workout_id, exercise_id, weight, reps) values (:w, :e, 60.0, 8)").param("w", workout).param("e", exercise).update();

        MockHttpServletResponse r = mvc.perform(get("/api/check-ins").header("X-Center-Id", center).header("Authorization", "Bearer " + jwt.issue(AccountType.USER, user, "http://x/"))
                .header("X-Real-IP", "10.9.5." + IP.getAndIncrement())).andReturn().getResponse();
        String body = r.getContentAsString(StandardCharsets.UTF_8);
        assertEquals(200, r.getStatus(), body);
        assertTrue(body.contains("\"routine_title\":\"전신 순환 루틴\""), body);
        assertTrue(body.contains("\"name\":\"" + TAG + "벤치\"") && body.contains("\"set_count\":2") && body.contains("\"total_reps\":18") && body.contains("\"max_weight\":60.0"), body);
        // 운동하지 않은 날은 빈 목록
        assertTrue(body.contains("\"routine_title\":null,\"workouts\":[]"), body);
    }

    @Test
    void theTitleIsTheFirstWorkoutsRoutineEvenWhenALaterOneHasOne() throws Exception {
        jdbc.sql("insert into check_ins (center_id, center_user_id, checked_in_at, checked_in_on) values (:c, :m, :a, :d)").param("c", center).param("m", centerUser).param("a", today + " 08:50:00").param("d", today.toString()).update();
        long routine = insert("insert into routines (center_id, center_user_id, trainer_id, title) values (" + center + ", " + centerUser + ", " + trainer + ", '나중 루틴')");
        long first = insert("insert into workouts (center_id, center_user_id, started_at, ended_at) values (" + center + ", " + centerUser + ", '" + today + " 09:00:00', '" + today + " 09:30:00')");
        long second = insert("insert into workouts (center_id, center_user_id, routine_id, started_at, ended_at) values (" + center + ", " + centerUser + ", " + routine + ", '" + today + " 09:00:00', '" + today + " 10:00:00')");
        for (long w : new long[] {first, second}) {
            jdbc.sql("insert into workout_sets (workout_id, exercise_id, weight, reps) values (:w, :e, 50.0, 10)").param("w", w).param("e", exercise).update();
        }
        MockHttpServletResponse r = mvc.perform(get("/api/check-ins").header("X-Center-Id", center).header("Authorization", "Bearer " + jwt.issue(AccountType.USER, user, "http://x/"))
                .header("X-Real-IP", "10.9.5." + IP.getAndIncrement())).andReturn().getResponse();
        String body = r.getContentAsString(StandardCharsets.UTF_8);
        assertEquals(200, r.getStatus(), body);
        // 시작 시각이 같으면 먼저 만든 운동이 먼저다. 첫 운동에 루틴이 없으면 제목도 없다
        assertTrue(body.contains("\"routine_title\":null,\"workouts\":[{") && body.contains("나중 루틴"), body);
    }
}
