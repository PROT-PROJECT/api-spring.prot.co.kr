package kr.co.prot.api.owner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.LocalDateTime;
import java.time.YearMonth;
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
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** 월 정산: 차감한 수업만, 월 합계 한 번 반올림, 보류, 마감 뒤 금액 고정, 트레이너 예상 정산 */
@SpringBootTest
@AutoConfigureMockMvc
class SettlementTest {

    static final AtomicInteger IP = new AtomicInteger(1);
    static final String TAG = "settle-test";

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @Autowired JwtIssuer jwt;

    final YearMonth now = YearMonth.now(Dates.SEOUL);
    final YearMonth prev = now.minusMonths(1);

    long owner;
    long otherOwner;
    long center;
    long member;
    long active;
    long resigned;
    long ticket;

    long insert(String sql) {
        jdbc.sql(sql).update();
        return jdbc.sql("select last_insert_id()").query(Long.class).single();
    }

    long owner(String suffix) {
        return insert("insert into owners (name, contact, email, password, created_at, updated_at) values ('" + TAG + "', '" + suffix + (System.nanoTime() % 10000000) + "', '" + TAG + suffix + System.nanoTime() + "@t.kr', 'x', now(), now())");
    }

    long center(long ownerId) {
        long id = insert("insert into centers (owner_id, name, code, business_number, address, created_at, updated_at) values (" + ownerId + ", '" + TAG + "', 'S" + (int) (Math.random() * 9000 + 1000) + "', '1234567890', '서울', now(), now())");
        jdbc.sql("insert into center_subscriptions (center_id, is_exempt, status, customer_key, created_at, updated_at) values (" + id + ", 1, 'PENDING', 'ck-" + id + "', now(), now())").update();
        jdbc.sql("update owners set center_id = " + id + " where id = " + ownerId).update();
        return id;
    }

    long trainer(String name, String state) {
        long id = insert("insert into trainers (name, gender, trainer_code, contact, created_at, updated_at) values ('" + name + "', 'MALE', '" + Long.toString(System.nanoTime(), 36).substring(3, 8).toUpperCase() + "', '0103" + (System.nanoTime() % 10000000) + "', now(), now())");
        jdbc.sql("insert into center_trainers (center_id, trainer_id, status, joined_on, created_at, updated_at) values (" + center + ", " + id + ", '" + state + "', curdate(), now(), now())").update();
        return id;
    }

    long ticket(long trainerId, long price, int count) {
        return insert("insert into pt_tickets (center_id, center_user_id, trainer_id, name, type, lesson_count, lesson_minutes, price, started_on, expired_on, created_at, updated_at) values ("
                + center + ", " + member + ", " + trainerId + ", 'PT', 'PAID', " + count + ", 60, " + price + ", curdate(), curdate(), now(), now())");
    }

    long lesson(long trainerId, long ticketId, LocalDateTime at, String state, String extra) {
        long id = insert("insert into lessons (center_id, center_user_id, trainer_id, pt_ticket_id, round, scheduled_started_at, scheduled_ended_at, status, created_at, updated_at) values ("
                + center + ", " + member + ", " + trainerId + ", " + ticketId + ", 1, '" + at + "', '" + at.plusMinutes(50) + "', '" + state + "', now(), now())");
        if (extra != null) {
            jdbc.sql("update lessons set " + extra + " where id = " + id).update();
        }
        return id;
    }

    LocalDateTime day(int d) {
        return prev.atDay(d).atTime(10, 0);
    }

    @BeforeEach
    void seed() {
        clean();
        owner = owner("0101");
        otherOwner = owner("0102");
        center = center(owner);
        member = insert("insert into center_users (center_id, name, contact, joined_on, created_at, updated_at) values (" + center + ", '회원', '01011112222', curdate(), now(), now())");
        active = trainer("가트레이너", "ACTIVE");
        resigned = trainer("나트레이너", "RESIGNED");
        ticket = ticket(active, 100000, 3);
    }

    @AfterEach
    void clean() {
        String centers = "(select id from centers where name = '" + TAG + "')";
        jdbc.sql("delete from settlement_holds where lesson_id in (select id from lessons where center_id in " + centers + ")").update();
        for (String table : new String[] {"settlement_items", "trainer_pay_settings", "center_settlement_settings", "lessons", "pt_tickets", "center_users"}) {
            jdbc.sql("delete from " + table + " where center_id in " + centers).update();
        }
        java.util.List<Long> trainers = jdbc.sql("select trainer_id from center_trainers where center_id in " + centers).query(Long.class).list();
        jdbc.sql("delete from center_trainers where center_id in " + centers).update();
        if (!trainers.isEmpty()) {
            jdbc.sql("delete from trainers where id in (:ids)").param("ids", trainers).update();
        }
        jdbc.sql("delete from center_subscriptions where center_id in " + centers).update();
        jdbc.sql("delete from centers where name = '" + TAG + "'").update();
        jdbc.sql("delete from owners where name = '" + TAG + "'").update();
    }

    ResultActions call(MockHttpServletRequestBuilder builder, AccountType type, long who, String body) throws Exception {
        builder.header("Authorization", "Bearer " + jwt.issue(type, who, "http://x/")).header("X-Real-IP", "10.8.8." + IP.getAndIncrement()).header("Accept", "application/json");
        if (type == AccountType.TRAINER) {
            builder.header("X-Center-Id", center);
        }
        if (body != null) {
            builder.contentType(MediaType.APPLICATION_JSON).content(body);
        }
        return mvc.perform(builder);
    }

    ResultActions month(YearMonth month) throws Exception {
        return call(get("/api/owner/settlements?month=" + month), AccountType.OWNER, owner, null).andExpect(status().isOk());
    }

    ResultActions close(YearMonth month) throws Exception {
        return call(post("/api/owner/settlements/close"), AccountType.OWNER, owner, "{\"month\":\"" + month + "\"}");
    }

    void rate(long trainerId, int rate) throws Exception {
        call(patch("/api/owner/settlement-setting/trainers/" + trainerId), AccountType.OWNER, owner, "{\"employment_type\":\"FREELANCE\",\"pay_rate\":" + rate + "}").andExpect(status().isOk());
    }

    @Test
    void closesOnlyDeductedLessonsAndKeepsTheConfirmedAmount() throws Exception {
        lesson(active, ticket, prev.atDay(1).atStartOfDay(), "COMPLETED", null);
        long lateCancel = lesson(active, ticket, day(2), "CANCELED", "is_late_canceled = 1");
        lesson(active, ticket, day(3), "CANCELED", "is_late_canceled = 1, is_no_show = 1");
        lesson(active, ticket, day(4), "CANCELED", null);
        lesson(active, ticket, day(5), "CANCELED", "restored_at = now()");
        lesson(active, ticket, day(6), "COMPLETED", "member_confirm_status = 'PENDING'");
        long disputed = lesson(active, ticket, day(7), "COMPLETED", "member_confirm_status = 'DISPUTED'");
        long held = lesson(active, ticket, day(8), "COMPLETED", "member_confirm_status = 'CONFIRMED'");
        lesson(active, ticket, prev.atEndOfMonth().atTime(23, 0), "COMPLETED", "member_confirm_status = 'AUTO_CONFIRMED'");
        lesson(active, ticket, now.atDay(1).atStartOfDay(), "COMPLETED", null);
        lesson(resigned, ticket(resigned, 90000, 1), day(9), "COMPLETED", null);

        // 지급률을 정하기 전에는 100% 로 보여 주고 마감은 막는다
        month(prev).andExpect(jsonPath("$.data.is_ended").value(true)).andExpect(jsonPath("$.data.due_on").value(now.atDay(5).toString()))
                .andExpect(jsonPath("$.data.trainers.length()").value(2))
                .andExpect(jsonPath("$.data.trainers[0].ready_count").value(5)).andExpect(jsonPath("$.data.trainers[0].ready_amount").value(166667))
                .andExpect(jsonPath("$.data.trainers[0].held_count").value(2)).andExpect(jsonPath("$.data.trainers[0].pay_rate").doesNotExist())
                .andExpect(jsonPath("$.data.trainers[1].ready_amount").value(90000));

        call(post("/api/owner/settlements/lessons/" + held + "/hold"), AccountType.OWNER, owner, "{\"reason\":\"시간 확인\"}").andExpect(status().isOk());
        month(prev).andExpect(jsonPath("$.data.trainers[0].ready_amount").value(133333)).andExpect(jsonPath("$.data.trainers[0].held_count").value(3));
        close(prev).andExpect(status().isForbidden()).andExpect(jsonPath("$.message").value("지급률을 정하지 않은 트레이너가 있어 마감할 수 없습니다."));

        rate(active, 50);
        rate(resigned, 100);
        close(now).andExpect(status().isForbidden()).andExpect(jsonPath("$.message").value("끝나지 않은 달은 마감할 수 없습니다."));
        close(prev).andExpect(status().isOk()).andExpect(jsonPath("$.data.trainers[0].confirmed_count").value(4))
                .andExpect(jsonPath("$.data.trainers[0].confirmed_amount").value(66667)).andExpect(jsonPath("$.data.confirmed_amount").value(156667))
                .andExpect(jsonPath("$.data.closed_at").isNotEmpty());
        close(prev).andExpect(status().isForbidden()).andExpect(jsonPath("$.message").value("마감할 수업이 없습니다."));

        // 지급률을 바꿔도 확정액은 그대로, 보류를 풀고 이의가 풀린 수업만 더 확정한다
        rate(active, 70);
        call(delete("/api/owner/settlements/lessons/" + held + "/hold"), AccountType.OWNER, owner, null).andExpect(status().isOk());
        jdbc.sql("update lessons set member_confirm_status = 'CONFIRMED' where id = " + disputed).update();
        month(prev).andExpect(jsonPath("$.data.trainers[0].confirmed_amount").value(66667)).andExpect(jsonPath("$.data.trainers[0].ready_count").value(2))
                .andExpect(jsonPath("$.data.trainers[0].ready_amount").value(46666));
        close(prev).andExpect(status().isOk()).andExpect(jsonPath("$.data.trainers[0].confirmed_amount").value(113333));

        call(post("/api/owner/settlements/lessons/" + lateCancel + "/hold"), AccountType.OWNER, owner, "{\"reason\":\"x\"}")
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.message").value("이미 마감해 확정한 수업입니다."));
        jdbc.sql("update lessons set is_late_canceled = 0, restored_at = now() where id = " + lateCancel).update();
        month(prev).andExpect(jsonPath("$.data.trainers[0].confirmed_amount").value(113333))
                .andExpect(jsonPath("$.data.trainers[0].lessons[?(@.id == " + lateCancel + ")].is_changed").value(true));
    }

    ResultActions closeExpecting(YearMonth month, String expectedAmount, String expectedCount) throws Exception {
        return call(post("/api/owner/settlements/close"), AccountType.OWNER, owner, "{\"month\":\"" + month + "\",\"expected_amount\":\"" + expectedAmount + "\",\"expected_count\":\"" + expectedCount + "\"}");
    }

    @Test
    void closeRefusesWhenTheLessonsChangedSinceTheOwnerLooked() throws Exception {
        rate(active, 50);
        lesson(active, ticket, day(2), "COMPLETED", null);
        lesson(active, ticket, day(3), "COMPLETED", null);
        month(prev).andExpect(jsonPath("$.data.ready_amount").value(33333)).andExpect(jsonPath("$.data.trainers[0].ready_count").value(2));
        // 창을 연 사이 수업이 하나 늘었다
        lesson(active, ticket, day(4), "COMPLETED", null);
        closeExpecting(prev, "33333", "2").andExpect(status().isForbidden()).andExpect(jsonPath("$.message").value("그 사이 수업이 바뀌었어요. 금액을 다시 확인해 주세요."));
        month(prev).andExpect(jsonPath("$.data.confirmed_amount").value(0)).andExpect(jsonPath("$.data.trainers[0].confirmed_count").value(0));
        // 수 하나만 달라도, 금액 하나만 달라도 거절한다
        closeExpecting(prev, "50000", "2").andExpect(status().isForbidden());
        closeExpecting(prev, "50000", "3").andExpect(status().isOk());
    }

    @Test
    void movingAConfirmedLessonToAnotherMonthShowsItAsChanged() throws Exception {
        rate(active, 100);
        long lessonId = lesson(active, ticket, day(2), "COMPLETED", null);
        close(prev).andExpect(status().isOk());
        month(prev).andExpect(jsonPath("$.data.trainers[0].lessons[0].is_changed").value(false));
        jdbc.sql("update lessons set scheduled_started_at = :at, scheduled_ended_at = :at where id = :id").param("at", now.atDay(3).atTime(10, 0)).param("id", lessonId).update();
        // 정산은 확정한 달에 남고, 수업 날짜가 달라졌다는 표시가 붙는다
        month(prev).andExpect(jsonPath("$.data.trainers[0].lessons.length()").value(1)).andExpect(jsonPath("$.data.trainers[0].lessons[0].is_changed").value(true));
        month(now).andExpect(jsonPath("$.data.trainers.length()").value(0));
    }

    @Test
    void savesBranchSettingAndRefusesOtherOwners() throws Exception {
        long mine = lesson(active, ticket, day(2), "COMPLETED", null);
        call(get("/api/owner/settlement-setting"), AccountType.OWNER, owner, null).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.closing_day").value(5)).andExpect(jsonPath("$.data.trainers.length()").value(2));
        call(patch("/api/owner/settlement-setting"), AccountType.OWNER, owner, "{\"closing_day\":29}").andExpect(status().isUnprocessableEntity());
        call(patch("/api/owner/settlement-setting"), AccountType.OWNER, owner, "{\"closing_day\":10,\"business_name\":\"주식회사 프로티\",\"contract_terms\":\"1조\"}")
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.business_name").value("주식회사 프로티")).andExpect(jsonPath("$.data.contract_terms").value("1조"));
        month(prev).andExpect(jsonPath("$.data.due_on").value(now.atDay(10).toString()));

        center(otherOwner);
        call(post("/api/owner/settlements/lessons/" + mine + "/hold"), AccountType.OWNER, otherOwner, "{\"reason\":\"x\"}").andExpect(status().isNotFound());
        call(patch("/api/owner/settlement-setting/trainers/" + active), AccountType.OWNER, otherOwner, "{\"pay_rate\":10}").andExpect(status().isNotFound());
        call(get("/api/owner/settlements?month=" + prev), AccountType.OWNER, otherOwner, null).andExpect(jsonPath("$.data.trainers.length()").value(0));
        call(get("/api/owner/settlements"), AccountType.TRAINER, active, null).andExpect(status().isUnauthorized());
    }

    @Test
    void trainerPreviewCountsNoShowWithTheSameRate() throws Exception {
        lesson(active, ticket, now.atDay(1).atTime(0, 0), "COMPLETED", null);
        lesson(active, ticket, now.atDay(1).atTime(1, 0), "CANCELED", "is_late_canceled = 1, is_no_show = 1");
        lesson(active, ticket, now.atDay(1).atTime(2, 0), "COMPLETED", "member_confirm_status = 'DISPUTED'");
        rate(active, 50);

        call(get("/api/trainer/settlement"), AccountType.TRAINER, active, null).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.lesson_count").value(2)).andExpect(jsonPath("$.data.settlement_amount").value(33333));
    }

    @Test
    void roundsOnceWithoutDroppingFractions() {
        var third = new Settlement.Line(1, 1, "", "", null, "LESSON", Settlement.State.READY, 100000, 3, null, null, false, null);
        assertEquals(100000, Settlement.total(java.util.List.of(third, third, third)));
        var half = new Settlement.Line(1, 1, "", "", null, "LESSON", Settlement.State.READY, 1, 6, null, null, false, null);
        assertEquals(1, Settlement.total(java.util.List.of(half, half, half)));
        assertEquals(0, Settlement.total(java.util.List.of()));
    }
}
