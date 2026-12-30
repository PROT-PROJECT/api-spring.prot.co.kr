package kr.co.prot.api.consultation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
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

/** 예약, 상담을 받는 기간(Dates.BOOKING_DAYS)의 경계. 스키마는 contract/ci/schema.sql 을 넣은 MySQL */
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

    long insert(String sql) {
        jdbc.sql(sql).update();
        return jdbc.sql("select last_insert_id()").query(Long.class).single();
    }

    @BeforeEach
    void seed() {
        clean();
        long owner = insert("insert into owners (contact, email, name, password, created_at, updated_at) values ('01000009911', '" + TAG + "@t.kr', '" + TAG + "', 'x', now(), now())");
        long center = insert("insert into centers (address, business_number, code, name, owner_id, created_at, updated_at) values ('주소', '1', 'BW001', '" + TAG + "', " + owner + ", now(), now())");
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
        assertEquals(expected, response.getStatus(), text);
        return JSON.readValue(text, Map.class);
    }

    String applyMessage(LocalDate date) throws Exception {
        String body = "{\"purpose\":\"PT\",\"visit_date\":\"" + date + "\",\"visit_time\":\"10:00\"}";
        return (String) call(post("/api/consultations").contentType("application/json").content(body), 403).get("message");
    }

    @Test
    void acceptsDatesInsideTheBookingWindowOnly() throws Exception {
        LocalDate today = LocalDate.now(Dates.SEOUL);
        assertEquals(Dates.BOOKING_DAYS, ((List<?>) call(get("/api/consultations/available-times"), 200).get("data")).size());
        // 상담이 모두 휴무인 센터라, 기간 안의 날짜는 기간 검사를 지나 다음 검사에서 거절된다
        assertEquals("상담 시간이 아닙니다.", applyMessage(today.plusDays(Dates.BOOKING_DAYS - 1)));
        assertEquals("오늘부터 " + Dates.BOOKING_DAYS + "일 안의 시간만 신청할 수 있습니다.", applyMessage(today.plusDays(Dates.BOOKING_DAYS)));
    }
}
