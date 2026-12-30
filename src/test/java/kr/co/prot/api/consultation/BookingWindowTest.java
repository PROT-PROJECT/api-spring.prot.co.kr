package kr.co.prot.api.consultation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import kr.co.prot.api.auth.AccountType;
import kr.co.prot.api.auth.JwtIssuer;
import kr.co.prot.api.center.CenterService;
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

/** 예약, 상담을 받는 기간(오늘부터 14일)의 경계. 상수가 바뀌면 걸리게 기대값은 숫자로 적는다. 스키마는 contract/ci/schema.sql 을 넣은 MySQL */
@SpringBootTest
@AutoConfigureMockMvc
class BookingWindowTest {

    static final JsonMapper JSON = JsonMapper.builder().build();
    static final String TAG = "bw-test";

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @Autowired JwtIssuer jwt;
    @Autowired CenterService centers;

    long user;
    long center;
    LocalDate today;

    long insert(String sql) {
        jdbc.sql(sql).update();
        return jdbc.sql("select last_insert_id()").query(Long.class).single();
    }

    @BeforeEach
    void seed() {
        clean();
        today = LocalDate.now(Dates.SEOUL);
        long owner = insert("insert into owners (contact, email, name, password, created_at, updated_at) values ('01000009911', '" + TAG + "@t.kr', '" + TAG + "', 'x', now(), now())");
        center = insert("insert into centers (address, business_number, code, name, owner_id, created_at, updated_at) values ('주소', '1', 'BW001', '" + TAG + "', " + owner + ", now(), now())");
        jdbc.sql("insert into center_subscriptions (center_id, customer_key, is_exempt, status, created_at, updated_at) values (" + center + ", '" + UUID.randomUUID() + "', 1, 'PENDING', now(), now())").update();
        // 요일 일곱과 공휴일 칸이 모두 있어야 한다. 14일 안에 공휴일이 끼면 그 요일은 한 번 더 돌아오므로 날짜로 고르지 않고 전부 만든다
        for (String day : List.of("MON", "TUE", "WED", "THU", "FRI", "SAT", "SUN", "HOLIDAY")) {
            jdbc.sql("insert into center_hours (center_id, type, day, start_time, end_time, is_closed, created_at, updated_at) values (:c, 'CONSULTATION', :d, '00:00', '00:00', 1, now(), now())")
                    .param("c", center).param("d", day).update();
        }
        user = insert("insert into users (name, center_id, created_at, updated_at) values ('" + TAG + "', " + center + ", now(), now())");
        insert("insert into center_users (center_id, user_id, contact, joined_on, name, created_at, updated_at) values (" + center + ", " + user + ", '01000009912', curdate(), '" + TAG + "', now(), now())");
    }

    @AfterEach
    void clean() {
        String mine = "(select id from centers where name = '" + TAG + "')";
        for (String table : List.of("pt_bookings", "availabilities", "pt_products", "center_trainers")) {
            jdbc.sql("delete from " + table + " where center_id in " + mine).update();
        }
        jdbc.sql("delete from trainers where name = '" + TAG + "'").update();
        jdbc.sql("delete from center_users where name = '" + TAG + "'").update();
        jdbc.sql("delete from users where name = '" + TAG + "'").update();
        jdbc.sql("delete from center_subscriptions where center_id in (select id from centers where name = '" + TAG + "')").update();
        jdbc.sql("delete from centers where name = '" + TAG + "'").update();
        jdbc.sql("delete from owners where name = '" + TAG + "'").update();
    }

    @SuppressWarnings("unchecked")
    Map<String, Object> call(MockHttpServletRequestBuilder builder, int expected) throws Exception {
        builder.header("Authorization", "Bearer " + jwt.issue(AccountType.USER, user, "http://x/")).header("X-Real-IP", "10.9.9.1");
        var response = mvc.perform(builder).andReturn().getResponse();
        String text = response.getContentAsString(StandardCharsets.UTF_8);
        // 자정을 넘겨 만든 응답은 기간이 하루 밀려 있어 견줄 수 없다
        assumeTrue(today.equals(LocalDate.now(Dates.SEOUL)), "서울 자정에 걸쳐 돌아 건너뜀");
        assertEquals(expected, response.getStatus(), text);
        return JSON.readValue(text, Map.class);
    }

    String applyMessage(LocalDate date) throws Exception {
        String body = "{\"purpose\":\"PT\",\"visit_date\":\"" + date + "\",\"visit_time\":\"10:00\"}";
        return (String) call(post("/api/consultations").contentType("application/json").content(body), 403).get("message");
    }

    MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder builder, String body) {
        return builder.contentType("application/json").content(body);
    }

    @Test
    void acceptsDatesInsideTheBookingWindowOnly() throws Exception {
        assertEquals(14, ((List<?>) call(get("/api/consultations/available-times"), 200).get("data")).size());
        // 상담이 모두 휴무인 센터라, 기간 안의 날짜는 기간 검사를 지나 다음 검사에서 거절된다
        assertEquals("상담 시간이 아닙니다.", applyMessage(today.plusDays(13)));
        assertEquals("오늘부터 14일 안의 시간만 신청할 수 있습니다.", applyMessage(today.plusDays(14)));
    }

    /** 트레이너 카드, 예약 시간 칸, 신청, 예약 변경이 14번째 날까지 받고 15번째 날은 받지 않는다 */
    @Test
    void ptBookingPathsUseTheSameWindow() throws Exception {
        LocalDate last = today.plusDays(13);
        LocalDate over = today.plusDays(14);
        long trainer = insert("insert into trainers (name, trainer_code, created_at, updated_at) values ('" + TAG + "', 'BWT01', now(), now())");
        insert("insert into center_trainers (center_id, trainer_id, status, joined_on, created_at, updated_at) values (" + center + ", " + trainer + ", 'ACTIVE', curdate(), now(), now())");
        for (LocalDate date : List.of(last, over)) {
            jdbc.sql("insert into availabilities (trainer_id, center_id, day, start_time, end_time, repeat_type, slot_minutes, started_on, ended_on, created_at, updated_at) values (:t, :c, :day, '10:00', '12:00', 'WEEKLY', 60, :d, :d, now(), now())")
                    .param("t", trainer).param("c", center).param("day", date.getDayOfWeek().name().substring(0, 3)).param("d", date).update();
        }
        long product = insert("insert into pt_products (center_id, trainer_id, type, name, lesson_count, lesson_minutes, price, valid_months, is_visible, created_at, updated_at) values (" + center + ", " + trainer + ", 'NORMAL', '" + TAG + "', 1, 60, 0, 1, 1, now(), now())");

        Map<?, ?> card = (Map<?, ?>) ((List<?>) call(get("/api/trainers"), 200).get("data")).get(0);
        assertEquals(List.of(last + " 10:00:00", last + " 11:00:00"), card.get("next_slots"));

        List<?> days = (List<?>) call(get("/api/trainers/" + trainer + "/availabilities/slots?pt_product_id=" + product), 200).get("data");
        assertEquals(14, days.size());
        assertEquals(List.of("10:00", "11:00"), ((Map<?, ?>) days.get(13)).get("slots"));

        String apply = "{\"trainer_id\":" + trainer + ",\"pt_product_id\":" + product + ",\"start_time\":\"10:00\",\"cancel_policy\":\"PREVIOUS_DAY\",\"date\":\"";
        String closed = "예약할 수 없는 시간입니다. 다른 시간을 골라 주세요.";
        assertEquals(closed, call(json(post("/api/pt-bookings"), apply + over + "\"}"), 403).get("message"));
        long booking = ((Number) ((Map<?, ?>) call(json(post("/api/pt-bookings"), apply + last + "\"}"), 200).get("data")).get("id")).longValue();

        assertEquals(14, ((List<?>) call(get("/api/pt-bookings/" + booking + "/slots"), 200).get("data")).size());
        String move = "/api/pt-bookings/" + booking + "/reschedule";
        assertEquals(closed, call(json(patch(move), "{\"date\":\"" + over + "\",\"start_time\":\"10:00\"}"), 403).get("message"));
        call(json(patch(move), "{\"date\":\"" + last + "\",\"start_time\":\"11:00\"}"), 200);
    }
}
