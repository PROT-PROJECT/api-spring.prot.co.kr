package kr.co.prot.api.owner;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.LocalDate;
import java.time.YearMonth;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;

/** 재등록률: 선결제와 30일째는 인정, 31일째와 전액 환불은 제외, 기간 없는 PT 는 다 쓴 날, 통합권은 판 지점에서 세고 다른 지점 갱신도 인정 */
@SpringBootTest
class ReRegistrationTest {

    static final String TAG = "rereg-test";

    @Autowired JdbcClient jdbc;

    long owner, center, other, trainer;
    int seq;

    long insert(String sql) {
        jdbc.sql(sql).update();
        return jdbc.sql("select last_insert_id()").query(Long.class).single();
    }

    @BeforeEach
    void seed() {
        owner = insert("insert into owners (name, contact, email, password) values ('" + TAG + "', '01000006921', '" + TAG + "@t.kr', 'x')");
        center = insert("insert into centers (owner_id, name, code, business_number, address) values (" + owner + ", '" + TAG + "', 'QW6C1', '5555555557', '서울')");
        other = insert("insert into centers (owner_id, name, code, business_number, address) values (" + owner + ", '" + TAG + "2', 'QW6C2', '5555555558', '서울')");
        trainer = insert("insert into trainers (name, contact, trainer_code) values ('" + TAG + "', '01000006922', 'QW6T1')");
    }

    @AfterEach
    void clean() {
        String both = " where center_id in (" + center + ", " + other + ")";
        for (String table : new String[] {"payments", "lessons", "pt_tickets", "memberships", "center_users"}) {
            jdbc.sql("delete from " + table + both).update();
        }
        jdbc.sql("delete from trainers where id = " + trainer).update();
        jdbc.sql("delete from centers where owner_id = " + owner).update();
        jdbc.sql("delete from owners where id = " + owner).update();
    }

    long person(long at) {
        return insert("insert into center_users (center_id, name, contact, joined_on) values (" + at + ", '" + TAG + "', '0100000" + (7000 + seq++) + "', '2026-01-01')");
    }

    long membership(long at, long who, String end, String paidOn) {
        long id = insert("insert into memberships (center_id, center_user_id, name, months, price, started_on, ended_on) values (" + at + ", " + who + ", '일반', 1, 1000, date_sub('" + end + "', interval 1 month), '" + end + "')");
        pay(at, who, "membership_id", id, paidOn);
        return id;
    }

    long ticket(long who, int lessons, String end, String paidOn) {
        long id = insert("insert into pt_tickets (center_id, center_user_id, trainer_id, name, type, lesson_count, lesson_minutes, price, started_on, expired_on) values ("
                + center + ", " + who + ", " + trainer + ", 'PT', 'NORMAL', " + lessons + ", 60, 1000, '2026-12-01', '" + end + "')");
        pay(center, who, "pt_ticket_id", id, paidOn);
        return id;
    }

    void pay(long at, long who, String column, long id, String paidOn) {
        jdbc.sql("insert into payments (center_id, center_user_id, " + column + ", product_name, amount, method, status, paid_at) values (" + at + ", " + who + ", " + id + ", '상품', 1000, 'CARD', 'PAID', '" + paidOn + " 10:00:00')").update();
    }

    Map<?, ?> group(long at, String name) {
        return (Map<?, ?>) ReRegistration.of(jdbc, at, YearMonth.of(2027, 2), LocalDate.of(2027, 3, 15)).get(name);
    }

    @Test
    void countsTheNextPaidTicketWithinThirtyDays() {
        long early = person(center);
        membership(center, early, "2027-02-10", "2027-01-05");
        membership(center, early, "2027-03-10", "2027-02-01");
        long day30 = person(center);
        membership(center, day30, "2027-02-12", "2027-01-05");
        membership(center, day30, "2027-04-12", "2027-03-14");
        long day31 = person(center);
        membership(center, day31, "2027-02-01", "2027-01-01");
        membership(center, day31, "2027-04-01", "2027-03-04");
        long refunded = person(center);
        long back = membership(center, refunded, "2027-02-20", "2027-01-05");
        jdbc.sql("update memberships set refunded_at = '2027-02-01 10:00:00' where id = " + back).update();
        jdbc.sql("update payments set status = 'REFUNDED', refund_amount = amount where membership_id = " + back).update();
        // 통합권: 이 지점에서 팔고 다른 지점에서 갱신
        long seller = person(center);
        long user = person(other);
        long sold = membership(center, seller, "2027-02-25", "2027-01-05");
        jdbc.sql("update memberships set bundle_id = id where id = " + sold).update();
        jdbc.sql("insert into memberships (center_id, center_user_id, name, months, price, started_on, ended_on, bundle_id) values (" + other + ", " + user + ", '일반', 1, 0, '2027-01-25', '2027-02-25', " + sold + ")").update();
        membership(other, user, "2027-03-25", "2027-02-20");
        // 같은 날 다음 달 것까지 두 번 산 회원
        long twice = person(center);
        membership(center, twice, "2027-02-08", "2027-01-08");
        membership(center, twice, "2027-03-08", "2027-01-08");

        assertEquals(5, group(center, "membership").get("target_count"));
        assertEquals(4L, group(center, "membership").get("re_count"));
        assertEquals(80L, group(center, "membership").get("rate"));
        assertEquals(true, group(center, "membership").get("provisional"));
        assertEquals(0, group(other, "membership").get("target_count"));

        long usedUp = person(center);
        long unlimited = ticket(usedUp, 1, "9999-12-31", "2027-01-05");
        insert("insert into lessons (center_id, center_user_id, trainer_id, pt_ticket_id, round, status, scheduled_started_at, scheduled_ended_at, ended_at) values ("
                + center + ", " + usedUp + ", " + trainer + ", " + unlimited + ", 1, 'COMPLETED', '2027-02-05 10:00:00', '2027-02-05 11:00:00', '2027-02-05 11:00:00')");
        long renewed = person(center);
        ticket(renewed, 10, "2027-02-15", "2027-01-05");
        ticket(renewed, 10, "2027-05-15", "2027-02-15");
        long stillLeft = person(center);
        ticket(stillLeft, 10, "9999-12-31", "2027-01-05");
        // 마지막 수업에 회원이 이의를 낸 기간 없는 PT 는 아직 다 쓴 것이 아니다
        long disputed = person(center);
        long held = ticket(disputed, 1, "9999-12-31", "2027-01-05");
        insert("insert into lessons (center_id, center_user_id, trainer_id, pt_ticket_id, round, status, member_confirm_status, scheduled_started_at, scheduled_ended_at, ended_at) values ("
                + center + ", " + disputed + ", " + trainer + ", " + held + ", 1, 'COMPLETED', 'DISPUTED', '2027-02-06 10:00:00', '2027-02-06 11:00:00', '2027-02-06 11:00:00')");

        assertEquals(2, group(center, "pt").get("target_count"));
        assertEquals(1L, group(center, "pt").get("re_count"));
        assertEquals(50L, group(center, "pt").get("rate"));
    }
}
