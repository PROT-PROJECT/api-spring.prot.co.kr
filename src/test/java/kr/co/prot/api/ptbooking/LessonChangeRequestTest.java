package kr.co.prot.api.ptbooking;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.UUID;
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

/** 확정 수업의 시간 변경은 트레이너 승인, 취소는 바로. 스키마는 contract/ci/schema.sql 을 넣은 MySQL */
@SpringBootTest
@AutoConfigureMockMvc
class LessonChangeRequestTest {

    static final AtomicInteger IP = new AtomicInteger(1);
    static final JsonMapper JSON = JsonMapper.builder().build();
    static final String TAG = "lc-test";
    static final DateTimeFormatter SQL = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 5000));

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @Autowired JwtIssuer jwt;
    @Autowired LessonRequestController requests;

    long owner;
    long center;
    long user;
    long centerUser;
    long trainer;
    long stranger;
    long ticket;
    long booking;
    long lesson;
    // 원래 수업은 3일 뒤 10시, 바꿀 시각은 4일 뒤 14시
    LocalDate today = LocalDate.now(Dates.SEOUL);
    LocalDateTime original = today.plusDays(3).atTime(10, 0);

    static String code() {
        return "L" + String.format("%04d", SEQ.getAndIncrement() % 10000);
    }

    long insert(String sql) {
        jdbc.sql(sql).update();
        return jdbc.sql("select last_insert_id()").query(Long.class).single();
    }

    long trainer() {
        long id = insert("insert into trainers (gender, name, trainer_code, created_at, updated_at) values ('M', '" + TAG + "', '" + code() + "', now(), now())");
        jdbc.sql("insert into center_trainers (center_id, trainer_id, status, joined_on, created_at, updated_at) values (" + center + ", " + id + ", 'ACTIVE', curdate(), now(), now())").update();
        return id;
    }

    @BeforeEach
    void seed() {
        clean();
        owner = insert("insert into owners (contact, email, name, password, created_at, updated_at) values ('0100000" + (int) (Math.random() * 9000 + 1000) + "', '" + TAG + System.nanoTime() + "@t.kr', '" + TAG + "', 'x', now(), now())");
        center = insert("insert into centers (address, business_number, code, name, owner_id, booking_cancel_policy, is_booking_restorable, created_at, updated_at) values ('주소', '1', '" + code() + "', '" + TAG + "', " + owner + ", 'PREVIOUS_DAY', 1, now(), now())");
        jdbc.sql("insert into center_subscriptions (center_id, customer_key, is_exempt, status, created_at, updated_at) values (" + center + ", '" + UUID.randomUUID() + "', 1, 'PENDING', now(), now())").update();
        user = insert("insert into users (name, created_at, updated_at) values ('" + TAG + "', now(), now())");
        centerUser = insert("insert into center_users (center_id, user_id, contact, joined_on, name, created_at, updated_at) values (" + center + ", " + user + ", '01011112222', curdate(), '" + TAG + "', now(), now())");
        trainer = trainer();
        stranger = trainer();
        jdbc.sql("insert into trainer_profiles (trainer_id, allows_booking_reschedule, created_at, updated_at) values (" + trainer + ", 1, now(), now())").update();
        for (String day : List.of("MON", "TUE", "WED", "THU", "FRI", "SAT", "SUN")) {
            jdbc.sql("insert into availabilities (trainer_id, center_id, day, start_time, end_time, repeat_type, slot_minutes, started_on, ended_on, created_at, updated_at) values ("
                    + trainer + ", " + center + ", '" + day + "', '09:00', '18:00', 'WEEKLY', 60, curdate(), curdate() + interval 60 day, now(), now())").update();
        }
        ticket = insert("insert into pt_tickets (center_id, center_user_id, trainer_id, name, type, lesson_count, lesson_minutes, price, started_on, expired_on, cancel_policy, is_restorable, created_at, updated_at) values ("
                + center + ", " + centerUser + ", " + trainer + ", '" + TAG + "', 'NORMAL', 10, 60, 1000, curdate() - interval 1 day, curdate() + interval 30 day, 'PREVIOUS_DAY', 1, now(), now())");
        booking = book(original, "ACCEPTED");
        lesson = lessonOf(booking, original);
    }

    long book(LocalDateTime at, String status) {
        return insert("insert into pt_bookings (center_id, center_user_id, trainer_id, pt_ticket_id, product_name, lesson_minutes, scheduled_started_at, scheduled_ended_at, cancel_policy, status, created_at, updated_at) values ("
                + center + ", " + centerUser + ", " + trainer + ", " + ticket + ", '" + TAG + "', 60, '" + at.format(SQL) + "', '" + at.plusHours(1).format(SQL) + "', 'PREVIOUS_DAY', '" + status + "', '" + LocalDateTime.now(Dates.SEOUL).format(SQL) + "', now())");
    }

    long lessonOf(long bookingId, LocalDateTime at) {
        return insert("insert into lessons (center_id, center_user_id, trainer_id, pt_ticket_id, pt_booking_id, round, scheduled_started_at, scheduled_ended_at, status, created_at, updated_at) values ("
                + center + ", " + centerUser + ", " + trainer + ", " + ticket + ", " + bookingId + ", 1, '" + at.format(SQL) + "', '" + at.plusHours(1).format(SQL) + "', 'SCHEDULED', now(), now())");
    }

    @AfterEach
    void clean() {
        String centers = " (select id from centers where name = '" + TAG + "')";
        jdbc.sql("delete from notifications where title = '" + TAG + "'").update();
        for (String table : List.of("settlement_items", "lesson_requests", "lessons", "pt_bookings", "pt_tickets", "availabilities", "center_trainers", "center_users", "center_subscriptions")) {
            jdbc.sql("delete from " + table + " where center_id in" + centers).update();
        }
        jdbc.sql("delete from trainer_profiles where trainer_id in (select id from trainers where name = '" + TAG + "')").update();
        jdbc.sql("delete from users where name = '" + TAG + "'").update();
        jdbc.sql("delete from trainers where name = '" + TAG + "'").update();
        jdbc.sql("delete from centers where name = '" + TAG + "'").update();
        jdbc.sql("delete from owners where name = '" + TAG + "'").update();
    }

    MockHttpServletRequestBuilder as(MockHttpServletRequestBuilder b, AccountType type, long id, String body) {
        b.header("Authorization", "Bearer " + jwt.issue(type, id, "http://x/")).header("X-Real-IP", "10.9.9." + IP.getAndIncrement()).header("X-Center-Id", center);
        return body == null ? b : b.contentType("application/json").content(body);
    }

    @SuppressWarnings("unchecked")
    Map<String, Object> call(MockHttpServletRequestBuilder b, int expected) throws Exception {
        var res = mvc.perform(b).andReturn().getResponse();
        String s = res.getContentAsString(StandardCharsets.UTF_8);
        assertEquals(expected, res.getStatus(), s);
        return s.isEmpty() ? Map.of() : JSON.readValue(s, Map.class);
    }

    String ask(LocalDate date, String start) {
        return "{\"type\":\"RESCHEDULE\",\"date\":\"" + date + "\",\"start_time\":\"" + start + "\"}";
    }

    long request() throws Exception {
        call(as(post("/api/pt-bookings/" + booking + "/change-requests"), AccountType.USER, user, ask(today.plusDays(4), "14:00")), 200);
        return jdbc.sql("select max(id) from lesson_requests where pt_booking_id = :b").param("b", booking).query(Long.class).single();
    }

    String value(String sql) {
        return jdbc.sql(sql).query(String.class).single();
    }

    String startsAt() {
        return value("select date_format(scheduled_started_at, '%Y-%m-%d %H:%i:%s') from lessons where id = " + lesson);
    }

    String status(long requestId) {
        return value("select status from lesson_requests where id = " + requestId);
    }

    @Test
    void requestKeepsBookingUntilTrainerApproves() throws Exception {
        long id = request();
        assertEquals(original.format(SQL), startsAt());
        // 기다리는 동안 다시 요청할 수 없다
        call(as(post("/api/pt-bookings/" + booking + "/change-requests"), AccountType.USER, user, ask(today.plusDays(5), "14:00")), 403);
        // 다른 트레이너는 보지도 답하지도 못한다
        assertEquals(List.of(), call(as(get("/api/trainer/change-requests"), AccountType.TRAINER, stranger, null), 200).get("data"));
        call(as(post("/api/trainer/change-requests/" + id + "/approve"), AccountType.TRAINER, stranger, null), 404);
        @SuppressWarnings("unchecked")
        var row = ((List<Map<String, Object>>) call(as(get("/api/trainer/change-requests"), AccountType.TRAINER, trainer, null), 200).get("data")).get(0);
        assertEquals("PENDING", row.get("status"));
        assertEquals(original.minusMinutes(30).format(SQL), row.get("approval_deadline_at"));
        // 대표는 시간 변경 요청을 다루지 않는다
        assertEquals(List.of(), call(as(get("/api/owner/lesson-requests"), AccountType.OWNER, owner, null), 200).get("data"));
        call(as(post("/api/owner/lesson-requests/" + id + "/approve"), AccountType.OWNER, owner, null), 404);

        call(as(post("/api/trainer/change-requests/" + id + "/approve"), AccountType.TRAINER, trainer, null), 200);
        assertEquals(today.plusDays(4).atTime(14, 0).format(SQL), startsAt());
        assertEquals("APPROVED", status(id));
        call(as(post("/api/trainer/change-requests/" + id + "/approve"), AccountType.TRAINER, trainer, null), 403);
        // 승인 상세에 보일 바꾸기 전 시각
        assertEquals(original.format(SQL), memberChangeRequest().get("previous_started_at"));
        // 그 뒤에 수업 시각이 다시 바뀌면 지난 변경이라 싣지 않는다
        jdbc.sql("update pt_bookings set scheduled_started_at = :s where id = :id").param("s", today.plusDays(5).atTime(9, 0)).param("id", booking).update();
        jdbc.sql("update lessons set scheduled_started_at = :s where id = :id").param("s", today.plusDays(5).atTime(9, 0)).param("id", lesson).update();
        assertNull(memberChangeRequest().get("previous_started_at"));
    }

    @SuppressWarnings("unchecked")
    Map<String, Object> memberChangeRequest() throws Exception {
        var data = (Map<String, Object>) call(as(get("/api/pt-bookings/" + booking), AccountType.USER, user, null), 200).get("data");
        return (Map<String, Object>) data.get("change_request");
    }

    @Test
    void takenSlotKeepsOriginalAndRejectAndWithdrawKeepItToo() throws Exception {
        long id = request();
        // 승인 전에 다른 수업이 그 시간을 차지하면 원래 예약을 유지하고 요청은 남는다
        long other = book(today.plusDays(4).atTime(14, 0), "ACCEPTED");
        lessonOf(other, today.plusDays(4).atTime(14, 0));
        call(as(post("/api/trainer/change-requests/" + id + "/approve"), AccountType.TRAINER, trainer, null), 403);
        assertEquals(original.format(SQL), startsAt());
        assertEquals("PENDING", status(id));
        call(as(post("/api/trainer/change-requests/" + id + "/reject"), AccountType.TRAINER, trainer, "{}"), 200);
        assertEquals("REJECTED", status(id));

        jdbc.sql("delete from lessons where pt_booking_id = " + other).update();
        jdbc.sql("delete from pt_bookings where id = " + other).update();
        long again = request();
        call(as(delete("/api/pt-bookings/" + booking + "/change-requests"), AccountType.USER, user, null), 200);
        assertEquals("WITHDRAWN", status(again));
        call(as(post("/api/trainer/change-requests/" + again + "/approve"), AccountType.TRAINER, trainer, null), 403);
        assertEquals(original.format(SQL), startsAt());
    }

    @Test
    void expiresThirtyMinutesBeforeTheEarlierLesson() throws Exception {
        LocalDateTime a = LocalDateTime.of(2030, 1, 10, 10, 0);
        assertEquals(a.minusMinutes(30), LessonRequestController.deadline(a, a.plusDays(1)));
        assertEquals(a.minusDays(1).minusMinutes(30), LessonRequestController.deadline(a, a.minusDays(1)));

        long id = request();
        requests.expire(id);
        assertEquals("PENDING", status(id));
        // 바꿀 시각이 30분 안으로 다가오면 끝난다
        jdbc.sql("update lesson_requests set requested_started_at = :s where id = " + id).param("s", LocalDateTime.now(Dates.SEOUL).plusMinutes(20)).update();
        requests.expire(id);
        assertEquals("EXPIRED", status(id));
        assertEquals(original.format(SQL), startsAt());
    }

    // 정기 작업이 꺼져 있어도 마감이 지난 요청은 조회·승인·철회에서 만료로 다룬다
    @Test
    void pastDeadlineIsExpiredWithoutTheScheduler() throws Exception {
        long id = request();
        jdbc.sql("update lesson_requests set requested_started_at = :s where id = " + id).param("s", LocalDateTime.now(Dates.SEOUL).plusMinutes(20)).update();
        @SuppressWarnings("unchecked")
        var data = (Map<String, Object>) call(as(get("/api/pt-bookings/" + booking), AccountType.USER, user, null), 200).get("data");
        assertEquals("EXPIRED", ((Map<?, ?>) data.get("change_request")).get("status"));
        @SuppressWarnings("unchecked")
        var row = ((List<Map<String, Object>>) call(as(get("/api/trainer/change-requests"), AccountType.TRAINER, trainer, null), 200).get("data")).get(0);
        assertEquals("EXPIRED", row.get("status"));
        assertEquals("PENDING", status(id));

        call(as(post("/api/trainer/change-requests/" + id + "/approve"), AccountType.TRAINER, trainer, null), 403);
        assertEquals("EXPIRED", status(id));
        assertEquals(original.format(SQL), startsAt());

        jdbc.sql("update lesson_requests set status = 'PENDING' where id = " + id).update();
        call(as(delete("/api/pt-bookings/" + booking + "/change-requests"), AccountType.USER, user, null), 403);
        assertEquals("EXPIRED", status(id));
    }

    // 닫히지 않고 남은 시간 변경 요청이 그 수업의 회차 복구 요청을 막지 않는다
    @Test
    void leftoverChangeRequestDoesNotBlockRestoreRequest() throws Exception {
        request();
        jdbc.sql("update lessons set status = 'CANCELED', is_late_canceled = 1 where id = " + lesson).update();
        jdbc.sql("insert into settlement_items (lesson_id, center_id, trainer_id, month, price, lesson_count, pay_rate, owner_id, closed_at) values ("
                + lesson + ", " + center + ", " + trainer + ", '2027-01', 1000, 10, 50, " + owner + ", now())").update();
        String body = "{\"reason\":\"착오\"}";
        call(as(post("/api/trainer/lessons/" + lesson + "/restore-requests"), AccountType.TRAINER, trainer, body), 200);
        call(as(post("/api/trainer/lessons/" + lesson + "/restore-requests"), AccountType.TRAINER, trainer, body), 403);
    }

    @Test
    void cancelInTimeIsImmediateAndClosesTheRequest() throws Exception {
        long id = request();
        // 대기 중인 신청으로 보고 누른 취소는 확정된 수업을 건드리지 않는다
        call(as(patch("/api/pt-bookings/" + booking + "/cancel"), AccountType.USER, user, "{\"only_pending\":true}"), 403);
        assertEquals("SCHEDULED", value("select status from lessons where id = " + lesson));
        // 예전 화면이 보내는 취소 요청은 받지 않는다
        call(as(post("/api/pt-bookings/" + booking + "/change-requests"), AccountType.USER, user, "{\"type\":\"CANCEL\"}"), 403);

        call(as(patch("/api/pt-bookings/" + booking + "/cancel"), AccountType.USER, user, "{}"), 200);
        assertEquals("CANCELED", value("select status from lessons where id = " + lesson));
        assertEquals("0", value("select is_late_canceled from lessons where id = " + lesson));
        assertEquals("CANCELED", value("select status from pt_bookings where id = " + booking));
        assertEquals("CANCELED", status(id));
    }

    @Test
    void bookingListShowsTheRequest() throws Exception {
        request();
        @SuppressWarnings("unchecked")
        var data = (Map<String, Object>) call(as(get("/api/pt-bookings/" + booking), AccountType.USER, user, null), 200).get("data");
        assertEquals(1, data.get("change_approval_required"));
        @SuppressWarnings("unchecked")
        var change = (Map<String, Object>) data.get("change_request");
        assertEquals("PENDING", change.get("status"));
        assertNotNull(change.get("approval_deadline_at"));
        assertNull(data.get("approval_required"));
    }
}
