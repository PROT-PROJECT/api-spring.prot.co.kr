package kr.co.prot.api.owner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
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
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 지점별 기구 이름: 지점 기구를 보여 주는 곳과 새 기록에만 쓰고, 저장된 기록과 다른 지점은 그대로 둔다 */
@SpringBootTest
@AutoConfigureMockMvc
class BranchExerciseNameTest {

    static final String TAG = "branch-name-test";
    static final String CONTACT = "01077770001";
    static final AtomicInteger IP = new AtomicInteger(1);
    static final JsonMapper JSON = JsonMapper.builder().build();

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @Autowired JwtIssuer jwt;

    long owner, center, other, user, centerUser, trainer, press, row;

    long insert(String sql) {
        jdbc.sql(sql).update();
        return jdbc.sql("select last_insert_id()").query(Long.class).single();
    }

    long center(String prefix) {
        String code = prefix + String.format("%04d", System.nanoTime() / 1000 % 10000);
        long id = insert("insert into centers (owner_id, name, code, business_number, address) values (" + owner + ", '" + TAG + "', '" + code + "', '1234567890', '서울')");
        jdbc.sql("insert into center_subscriptions (center_id, is_exempt, status, customer_key) values (" + id + ", 1, 'ACTIVE', '" + TAG + id + "')").update();
        return id;
    }

    long exercise(String name) {
        return insert("insert into exercises (name, part, `order`) values ('" + name + "', 'CHEST', 1)");
    }

    @BeforeEach
    void seed() {
        clean();
        owner = insert("insert into owners (name, contact, email, password) values ('" + TAG + "', '01077770002', '" + TAG + "@t.kr', 'x')");
        center = center("N");
        other = center("M");
        jdbc.sql("update owners set center_id = " + center + " where id = " + owner).update();
        user = insert("insert into users (name, contact, center_id) values ('" + TAG + "', '" + CONTACT + "', " + center + ")");
        centerUser = insert("insert into center_users (center_id, user_id, name, contact, joined_on) values (" + center + ", " + user + ", '" + TAG + "', '" + CONTACT + "', curdate())");
        trainer = insert("insert into trainers (name, trainer_code) values ('" + TAG + "', 'B" + System.nanoTime() / 1000 % 10000 + "')");
        insert("insert into center_trainers (center_id, trainer_id, status, joined_on) values (" + center + ", " + trainer + ", 'ACTIVE', '2026-01-02')");
        jdbc.sql("insert into trainer_users (trainer_id, center_user_id, source) values (" + trainer + ", " + centerUser + ", 'TICKET')").update();
        press = exercise(TAG + "-press");
        row = exercise(TAG + "-row");
        for (long c : new long[] {center, other}) {
            for (long e : new long[] {press, row}) {
                jdbc.sql("insert into center_exercises (center_id, exercise_id) values (" + c + ", " + e + ")").update();
            }
        }
    }

    @AfterEach
    void clean() {
        String centers = "(select id from centers where name = '" + TAG + "')";
        String routines = "(select id from routines where center_id in " + centers + ")";
        String lessons = "(select id from lessons where center_id in " + centers + ")";
        String journals = "(select id from lesson_journals where lesson_id in " + lessons + ")";
        for (String sql : List.of(
                "delete from workout_sets where workout_id in (select id from workouts where center_id in " + centers + ")",
                "delete from workouts where center_id in " + centers,
                "delete from check_ins where center_id in " + centers,
                "delete from lesson_journal_sets where lesson_journal_exercise_id in (select id from lesson_journal_exercises where lesson_journal_id in " + journals + ")",
                "delete from lesson_journal_exercises where lesson_journal_id in " + journals,
                "delete from lesson_journals where lesson_id in " + lessons,
                "delete from lessons where center_id in " + centers,
                "delete from routine_sets where routine_exercise_id in (select id from routine_exercises where routine_id in " + routines + ")",
                "delete from routine_exercises where routine_id in " + routines,
                "delete from routines where center_id in " + centers,
                "delete from pt_tickets where center_id in " + centers,
                "delete from notifications where account_type = 'user' and account_id in (select id from users where name = '" + TAG + "')",
                "delete from center_exercises where center_id in " + centers,
                "delete from exercises where name like '" + TAG + "%'",
                "delete from trainer_users where trainer_id in (select id from trainers where name = '" + TAG + "')",
                "delete from center_users where center_id in " + centers,
                "delete from center_trainers where center_id in " + centers,
                "delete from center_subscriptions where center_id in " + centers,
                "delete from centers where name = '" + TAG + "'",
                "delete from owners where name = '" + TAG + "'",
                "delete from trainers where name = '" + TAG + "'",
                "delete from users where name = '" + TAG + "'")) {
            jdbc.sql(sql).update();
        }
    }

    JsonNode send(MockHttpServletRequestBuilder request, AccountType type, long id, long centerId, String body, int status) throws Exception {
        request.header("X-Real-IP", "10.7.7." + IP.getAndIncrement()).header("X-Center-Id", centerId).header("Authorization", "Bearer " + jwt.issue(type, id, "http://x/"));
        if (body != null) {
            request.contentType("application/json").content(body);
        }
        var res = mvc.perform(request).andReturn().getResponse();
        String text = res.getContentAsString(StandardCharsets.UTF_8);
        assertEquals(status, res.getStatus(), text);
        return JSON.readTree(text);
    }

    void rename(long exerciseId, String body, int status) throws Exception {
        send(patch("/api/owner/center-exercises/" + exerciseId), AccountType.OWNER, owner, center, body, status);
    }

    String centerName(long centerId, long exerciseId) {
        return jdbc.sql("select custom_name from center_exercises where center_id = :c and exercise_id = :e").param("c", centerId).param("e", exerciseId)
                .query((rs, n) -> rs.getString(1)).list().get(0);
    }

    String recorded(String table, String where) {
        return jdbc.sql("select exercise_name from " + table + " where " + where + " order by id desc limit 1").query((rs, n) -> rs.getString(1)).list().get(0);
    }

    long newRoutine(long exerciseId) throws Exception {
        String body = "{\"center_user_id\":" + centerUser + ",\"is_draft\":false,\"title\":\"가슴\",\"body_part\":\"CHEST\",\"difficulty\":\"BEGINNER\",\"target_minutes\":30,"
                + "\"routine_exercises\":[{\"exercise_id\":" + exerciseId + ",\"routine_sets\":[{\"type\":\"MAIN\",\"weight\":20,\"reps\":10}]}]}";
        send(post("/api/trainer/routines"), AccountType.TRAINER, trainer, center, body, 200);
        return jdbc.sql("select max(id) from routines where center_user_id = " + centerUser).query(Long.class).single();
    }

    String shownInRoutine(long routine) throws Exception {
        JsonNode body = send(get("/api/trainer/routines/" + routine), AccountType.TRAINER, trainer, center, null, 200);
        return body.at("/data/routine_exercises/0/exercise/name").asString();
    }

    /** 같은 운동 항목을 둔 채 루틴을 다시 저장한다 */
    void editKeepingExercise(long routine, long exerciseId) throws Exception {
        long item = jdbc.sql("select id from routine_exercises where routine_id = " + routine).query(Long.class).single();
        String body = "{\"is_draft\":false,\"title\":\"가슴 2\",\"body_part\":\"CHEST\",\"difficulty\":\"BEGINNER\",\"target_minutes\":30,"
                + "\"routine_exercises\":[{\"id\":" + item + ",\"exercise_id\":" + exerciseId + ",\"routine_sets\":[{\"type\":\"MAIN\",\"weight\":25,\"reps\":8}]}]}";
        send(patch("/api/trainer/routines/" + routine), AccountType.TRAINER, trainer, center, body, 200);
    }

    @Test
    void branchNameIsShownForThisBranchOnlyAndCanBeCleared() throws Exception {
        String common = TAG + "-press";
        rename(press, "{\"quantity\":1,\"name\":\"지점 프레스\"}", 200);
        // 이름을 안 보내면 그대로다
        rename(press, "{\"quantity\":2}", 200);
        assertEquals("지점 프레스", centerName(center, press));
        assertNull(centerName(other, press));
        assertEquals(common, jdbc.sql("select name from exercises where id = " + press).query(String.class).single());

        JsonNode owned = send(get("/api/owner/exercises?ownership=owned&word=지점 프레"), AccountType.OWNER, owner, center, null, 200);
        assertEquals("지점 프레스", owned.at("/data/0/name").asString());
        assertEquals(common, owned.at("/data/0/default_name").asString());
        assertEquals("지점 프레스", send(get("/api/trainer/exercises?word=지점 프레"), AccountType.TRAINER, trainer, center, null, 200).at("/data/0/name").asString());
        assertEquals("지점 프레스", send(get("/api/trainer/library-exercises?word=" + common), AccountType.TRAINER, trainer, center, null, 200).at("/data/0/name").asString());
        assertEquals(common, send(get("/api/owner/exercises?ownership=owned&word=" + common), AccountType.OWNER, owner, other, null, 200).at("/data/0/name").asString());

        // 빈 값, 공용 이름과 같은 값은 비운다
        rename(press, "{\"quantity\":2,\"name\":\"  \"}", 200);
        assertNull(centerName(center, press));
        rename(press, "{\"quantity\":2,\"name\":\"지점 프레스\"}", 200);
        rename(press, "{\"quantity\":2,\"name\":\"" + common + "\"}", 200);
        assertNull(centerName(center, press));
        rename(press, "{\"quantity\":2,\"name\":\"" + "가".repeat(51) + "\"}", 422);
    }

    @Test
    void savedRecordsKeepTheNameTheyWereSavedWith() throws Exception {
        String common = TAG + "-press";
        long before = newRoutine(press);
        rename(press, "{\"quantity\":1,\"name\":\"지점 프레스\"}", 200);
        // 이름을 바꾸기 전에 저장한 루틴은 다시 저장해도 그대로다
        assertEquals(common, shownInRoutine(before));
        editKeepingExercise(before, press);
        assertEquals(common, shownInRoutine(before));

        long after = newRoutine(press);
        assertEquals("지점 프레스", shownInRoutine(after));
        rename(press, "{\"quantity\":1,\"name\":\"둘째 이름\"}", 200);
        editKeepingExercise(after, press);
        assertEquals("지점 프레스", shownInRoutine(after));
        // 운동을 다른 것으로 바꾸면 그때의 이름을 남긴다
        rename(row, "{\"quantity\":1,\"name\":\"지점 로우\"}", 200);
        editKeepingExercise(after, row);
        assertEquals("지점 로우", shownInRoutine(after));
        editKeepingExercise(after, press);
        assertEquals("둘째 이름", shownInRoutine(after));
    }

    @Test
    void journalAndWorkoutCarryTheRoutineName() throws Exception {
        rename(press, "{\"quantity\":1,\"name\":\"지점 프레스\"}", 200);
        long routine = newRoutine(press);
        rename(press, "{\"quantity\":1,\"name\":\"둘째 이름\"}", 200);
        rename(row, "{\"quantity\":1,\"name\":\"지점 로우\"}", 200);

        long ticket = insert("insert into pt_tickets (center_id, center_user_id, trainer_id, name, type, lesson_count, lesson_minutes, price, started_on, expired_on) values ("
                + center + ", " + centerUser + ", " + trainer + ", 'PT', 'NORMAL', 10, 60, 1000, curdate(), curdate() + interval 30 day)");
        LocalDateTime now = LocalDateTime.now(Dates.SEOUL);
        DateTimeFormatter format = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
        long lesson = insert("insert into lessons (center_id, center_user_id, trainer_id, pt_ticket_id, round, status, scheduled_started_at, scheduled_ended_at) values (" + center + ", " + centerUser + ", "
                + trainer + ", " + ticket + ", 1, 'SCHEDULED', '" + now.format(format) + "', '" + now.plusHours(1).format(format) + "')");
        send(patch("/api/trainer/lessons/" + lesson + "/start"), AccountType.TRAINER, trainer, center, "{\"routine_id\":" + routine + "}", 200);
        assertEquals("지점 프레스", recorded("lesson_journal_exercises", "exercise_id = " + press));
        // 루틴에 없던 운동은 끝난 수업의 일지에만 더할 수 있다
        jdbc.sql("update lessons set status = 'COMPLETED', ended_at = :now where id = " + lesson).param("now", now).update();
        send(post("/api/trainer/lessons/" + lesson + "/journal/exercises"), AccountType.TRAINER, trainer, center, "{\"exercises\":[{\"exercise_id\":" + row + ",\"sets\":[{\"weight\":20,\"reps\":10}]}]}", 200);
        assertEquals("지점 로우", recorded("lesson_journal_exercises", "exercise_id = " + row));

        jdbc.sql("insert into check_ins (center_id, center_user_id, checked_in_at, checked_in_on) values (:c, :m, :a, :d)").param("c", center).param("m", centerUser)
                .param("a", now.format(format)).param("d", LocalDate.now(Dates.SEOUL).toString()).update();
        long workout = send(post("/api/workouts"), AccountType.USER, user, center, "{\"routine_id\":" + routine + "}", 200).at("/data/id").asLong();
        long set = jdbc.sql("select rs.id from routine_sets rs join routine_exercises re on re.id = rs.routine_exercise_id where re.routine_id = " + routine).query(Long.class).single();
        send(post("/api/workouts/" + workout + "/sets"), AccountType.USER, user, center, "{\"routine_set_id\":" + set + ",\"weight\":20,\"reps\":10}", 200);
        assertEquals("지점 프레스", recorded("workout_sets", "workout_id = " + workout));
        String detail = send(get("/api/workouts/" + workout), AccountType.USER, user, center, null, 200).toString();
        assertEquals(true, detail.contains("\"exercise_name\":\"지점 프레스\""), detail);
        String checkIns = send(get("/api/check-ins"), AccountType.USER, user, center, null, 200).toString();
        assertEquals(true, checkIns.contains("\"name\":\"지점 프레스\""), checkIns);
    }
}
