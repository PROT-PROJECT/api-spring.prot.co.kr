package kr.co.prot.api.trainerapp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.nio.charset.StandardCharsets;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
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
import tools.jackson.databind.json.JsonMapper;

/** POST, PATCH /api/trainer/availabilities 의 선택 입력 date (Y-m-d): 그 날짜가 든 주부터 시작한다. 시각은 시험을 도는 날의 오늘 기준 */
@SpringBootTest
@AutoConfigureMockMvc
class TrainerAvailabilityDateTest {

    static final AtomicInteger IP = new AtomicInteger(1);
    static final JsonMapper JSON = JsonMapper.builder().build();
    static final String TAG = "av-date-test";

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @Autowired JwtIssuer jwt;

    long trainer;
    long center;
    final LocalDate today = LocalDate.now(Dates.SEOUL);

    long insert(String sql) {
        jdbc.sql(sql).update();
        return jdbc.sql("select last_insert_id()").query(Long.class).single();
    }

    @BeforeEach
    void seed() {
        clean();
        String t = LocalDateTime.now(Dates.SEOUL).withNano(0).toString().replace('T', ' ');
        long owner = insert("insert into owners (contact, email, name, password, created_at, updated_at) values ('0100000" + (int) (Math.random() * 9000 + 1000) + "', '" + TAG + System.nanoTime() + "@t.kr', '" + TAG + "', 'x', '" + t + "', '" + t + "')");
        center = insert("insert into centers (address, business_number, code, name, owner_id, created_at, updated_at) values ('주소', '1', 'D" + (int) (Math.random() * 9000 + 1000) + "', '" + TAG + "', " + owner + ", '" + t + "', '" + t + "')");
        insert("insert into center_subscriptions (center_id, is_exempt, status, customer_key, created_at, updated_at) values (" + center + ", 1, 'ACTIVE', '" + TAG + System.nanoTime() + "', '" + t + "', '" + t + "')");
        trainer = insert("insert into trainers (name, trainer_code, created_at, updated_at) values ('" + TAG + "', 'V" + (int) (Math.random() * 9000 + 1000) + "', '" + t + "', '" + t + "')");
        insert("insert into center_trainers (center_id, trainer_id, status, joined_on, created_at, updated_at) values (" + center + ", " + trainer + ", 'ACTIVE', '" + today + "', '" + t + "', '" + t + "')");
    }

    @AfterEach
    void clean() {
        jdbc.sql("delete from availabilities where trainer_id in (select id from trainers where name = '" + TAG + "')").update();
        jdbc.sql("delete from center_trainers where trainer_id in (select id from trainers where name = '" + TAG + "')").update();
        jdbc.sql("delete from trainers where name = '" + TAG + "'").update();
        jdbc.sql("delete from center_subscriptions where center_id in (select id from centers where name = '" + TAG + "')").update();
        jdbc.sql("delete from centers where name = '" + TAG + "'").update();
        jdbc.sql("delete from owners where name = '" + TAG + "'").update();
    }

    MockHttpServletRequestBuilder as(MockHttpServletRequestBuilder b, String body) {
        return b.header("Authorization", "Bearer " + jwt.issue(AccountType.TRAINER, trainer, "http://x/")).header("X-Real-IP", "10.8.8." + IP.getAndIncrement())
                .header("X-Center-Id", String.valueOf(center)).contentType("application/json").content(body);
    }

    @SuppressWarnings("unchecked")
    Map<String, Object> call(MockHttpServletRequestBuilder b, int expected) throws Exception {
        var res = mvc.perform(b).andReturn().getResponse();
        String s = res.getContentAsString(StandardCharsets.UTF_8);
        assertEquals(expected, res.getStatus(), s);
        return JSON.readValue(s, Map.class);
    }

    String body(String day, String repeat, String extra) {
        return "{\"day\":\"" + day + "\",\"start_time\":\"10:00\",\"end_time\":\"12:00\",\"repeat_type\":\"" + repeat + "\",\"slot_minutes\":60,\"notify_users\":0" + extra + "}";
    }

    static String day(LocalDate d) {
        return d.getDayOfWeek().name().substring(0, 3);
    }

    @SuppressWarnings("unchecked")
    LocalDate startedOn(Map<String, Object> res) {
        return LocalDate.parse((String) ((Map<String, Object>) res.get("data")).get("started_on"));
    }

    @SuppressWarnings("unchecked")
    long idOf(Map<String, Object> res) {
        return ((Number) ((Map<String, Object>) res.get("data")).get("id")).longValue();
    }

    @Test
    @SuppressWarnings("unchecked")
    void wrongDateFormatIsRefused() throws Exception {
        for (String bad : new String[] {"2026/05/20", "20260520", "내일", "2026-13-01", "2026-02-30"}) {
            Map<String, Object> res = call(as(post("/api/trainer/availabilities"), body("FRI", "THIS_WEEK", ",\"date\":\"" + bad + "\"")), 422);
            Map<String, Object> errors = (Map<String, Object>) res.get("errors");
            assertTrue(errors.containsKey("date"), JSON.writeValueAsString(res));
            assertTrue(errors.get("date").toString().contains("날짜"), JSON.writeValueAsString(res));
        }
        assertEquals(0, jdbc.sql("select count(*) from availabilities where trainer_id = :t").param("t", trainer).query(Long.class).single());
    }

    // 저장할 수 없는 먼 날짜는 오류(500)가 아니라 거절이어야 한다 (DB 날짜는 9999년까지). date 와 기존 ended_on 모두
    @Test
    void impossiblyFarDatesAreRefusedNotCrashed() throws Exception {
        for (String far : new String[] {"+12345-01-01", "-0001-01-01", "12345-01-01"}) {
            call(as(post("/api/trainer/availabilities"), body("MON", "THIS_WEEK", ",\"date\":\"" + far + "\"")), 422);
            call(as(post("/api/trainer/availabilities"), body("MON", "WEEKLY", ",\"ended_on\":\"" + far + "\"")), 422);
        }
        // 9999년 마지막 주의 일요일은 10000년이라 저장할 수 없다 (그 주의 월요일은 저장할 수 있다)
        call(as(post("/api/trainer/availabilities"), body("SUN", "THIS_WEEK", ",\"date\":\"9999-12-31\"")), 403);
        assertEquals(0, jdbc.sql("select count(*) from availabilities where trainer_id = :t").param("t", trainer).query(Long.class).single());
        assertEquals(LocalDate.of(9999, 12, 27), startedOn(call(as(post("/api/trainer/availabilities"), body("MON", "THIS_WEEK", ",\"date\":\"9999-12-31\"")), 200)));
    }

    @Test
    void thisWeekStartsInTheWeekOfTheChosenDate() throws Exception {
        LocalDate nextWeek = today.with(DayOfWeek.MONDAY).plusWeeks(1);
        // 다음 주 수요일을 골랐으면 그 주 금요일
        assertEquals(nextWeek.plusDays(4), startedOn(call(as(post("/api/trainer/availabilities"), body("FRI", "THIS_WEEK", ",\"date\":\"" + nextWeek.plusDays(2) + "\"")), 200)));
        // 같은 날짜를 다시 보내면 겹친다
        call(as(post("/api/trainer/availabilities"), body("FRI", "THIS_WEEK", ",\"date\":\"" + nextWeek.plusDays(2) + "\"")), 403);
        // 날짜가 없으면 이번 주(오늘 기준): 오늘 요일은 지나지 않았다
        assertEquals(today, startedOn(call(as(post("/api/trainer/availabilities"), body(day(today), "THIS_WEEK", "")), 200)));
    }

    @Test
    void repeatingStartsAtTheFirstMatchingDayFromTheChosenWeek() throws Exception {
        LocalDate nextWeek = today.with(DayOfWeek.MONDAY).plusWeeks(1);
        String until = nextWeek.plusWeeks(10).toString();
        // 일요일을 골라도 그 주 월요일부터 센다
        Map<String, Object> res = call(as(post("/api/trainer/availabilities"), body("THU", "WEEKLY", ",\"ended_on\":\"" + until + "\",\"date\":\"" + nextWeek.plusDays(6) + "\"")), 200);
        assertEquals(nextWeek.plusDays(3), startedOn(res));
        // 지난 주를 골랐으면 오늘부터
        LocalDate expected = today;
        while (!day(expected).equals("TUE")) {
            expected = expected.plusDays(1);
        }
        assertEquals(expected, startedOn(call(as(post("/api/trainer/availabilities"), body("TUE", "BIWEEKLY", ",\"ended_on\":\"" + until + "\",\"date\":\"" + today.minusWeeks(3) + "\"")), 200)));
    }

    @Test
    void editKeepsStartWhenDayAndRepeatStaySame() throws Exception {
        LocalDate nextWeek = today.with(DayOfWeek.MONDAY).plusWeeks(1);
        long id = idOf(call(as(post("/api/trainer/availabilities"), body("FRI", "THIS_WEEK", ",\"date\":\"" + nextWeek + "\"")), 200));
        // 요일, 반복이 그대로인 수정은 date 를 보내도 시작일을 지킨다 (시간만 바뀐다)
        String edit = "{\"day\":\"FRI\",\"start_time\":\"13:00\",\"end_time\":\"15:00\",\"repeat_type\":\"THIS_WEEK\",\"slot_minutes\":60,\"notify_users\":0,\"date\":\"" + nextWeek.plusWeeks(2) + "\"}";
        assertEquals(nextWeek.plusDays(4), startedOn(call(as(patch("/api/trainer/availabilities/" + id), edit), 200)));
        // 요일을 바꾸면 고른 날짜가 든 주의 새 요일
        assertEquals(nextWeek.plusDays(5), startedOn(call(as(patch("/api/trainer/availabilities/" + id), body("SAT", "THIS_WEEK", ",\"date\":\"" + nextWeek.plusDays(4) + "\"")), 200)));
    }

    @Test
    void scopeEditIgnoresDate() throws Exception {
        LocalDate d = today.with(DayOfWeek.MONDAY).plusWeeks(1);
        String until = d.plusWeeks(8).toString();
        long id = idOf(call(as(post("/api/trainer/availabilities"), body("WED", "WEEKLY", ",\"ended_on\":\"" + until + "\"")), 200));
        LocalDate occurrence = startedOn(call(as(patch("/api/trainer/availabilities/" + id), body("WED", "WEEKLY", ",\"ended_on\":\"" + until + "\"")), 200)).plusWeeks(2);
        // scope + occurrence_date 로 고치면 date 는 쓰지 않는다: 그 회차의 주에서 시작
        Map<String, Object> res = call(as(patch("/api/trainer/availabilities/" + id), body("THU", "WEEKLY", ",\"ended_on\":\"" + until + "\",\"scope\":\"FOLLOWING\",\"occurrence_date\":\"" + occurrence + "\",\"date\":\"" + occurrence.plusWeeks(5) + "\"")), 200);
        assertEquals(occurrence.plusDays(1), startedOn(res));
    }
}
