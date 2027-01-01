package kr.co.prot.api.growth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.jayway.jsonpath.JsonPath;
import java.nio.charset.StandardCharsets;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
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
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** 칭호는 누적 출석일 기준이고, 통합 회원권은 두 지점의 출석일을 합쳐 연속 달성을 센다 */
@SpringBootTest
@AutoConfigureMockMvc
class AttendanceTitleTest {

    static final String TAG = "attendance-title-test";
    static final AtomicInteger IP = new AtomicInteger(1);

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @Autowired JwtIssuer jwt;

    final LocalDate today = LocalDate.now(Dates.SEOUL);
    final LocalDate monday = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
    final List<Long> centers = new ArrayList<>();
    final List<Long> centerUsers = new ArrayList<>();
    long owner, user;

    long insert(String sql) {
        jdbc.sql(sql).update();
        return jdbc.sql("select last_insert_id()").query(Long.class).single();
    }

    @BeforeEach
    void seed() {
        centers.clear();
        centerUsers.clear();
        String contact = "010" + String.format("%08d", ThreadLocalRandom.current().nextInt(100_000_000));
        owner = insert("insert into owners (name, contact, email, password) values ('" + TAG + "', '01000007777', '" + TAG + System.nanoTime() + "@x.kr', 'x')");
        for (int i = 0; i < 3; i++) {
            String code;
            do {
                code = "T" + String.format("%04d", ThreadLocalRandom.current().nextInt(10000));
            } while (jdbc.sql("select count(*) from centers where code = :c").param("c", code).query(Long.class).single() > 0);
            long center = insert("insert into centers (owner_id, name, code, business_number, address, check_in_code, is_point_enabled) values (" + owner + ", '" + TAG + i + "', '" + code + "', '7777777777', '서울', 'qr-" + i + "', 0)");
            jdbc.sql("insert into center_subscriptions (center_id, customer_key, is_exempt, status) values (:c, :k, 1, 'PENDING')").param("c", center).param("k", TAG + System.nanoTime()).update();
            centers.add(center);
        }
        user = insert("insert into users (name, contact, center_id) values ('" + TAG + "', '" + contact + "', " + centers.get(0) + ")");
        for (long center : centers) {
            centerUsers.add(insert("insert into center_users (center_id, user_id, name, contact, joined_on, linked_at) values (" + center + ", " + user + ", '회원', '" + contact + "', '2026-01-01', now())"));
        }
    }

    @AfterEach
    void clean() {
        jdbc.sql("delete from xp_histories where user_id = :u").param("u", user).update();
        for (String t : List.of("check_ins", "memberships", "center_users", "center_subscriptions")) {
            jdbc.sql("delete from " + t + " where center_id in (:c)").param("c", centers).update();
        }
        jdbc.sql("delete from users where id = :u").param("u", user).update();
        jdbc.sql("delete from centers where id in (:c)").param("c", centers).update();
        jdbc.sql("delete from owners where id = :o").param("o", owner).update();
    }

    void attend(int center, LocalDate day) {
        jdbc.sql("insert into check_ins (center_id, center_user_id, checked_in_at, checked_in_on) values (:c, :m, :a, :d)")
                .param("c", centers.get(center)).param("m", centerUsers.get(center)).param("a", day + " 09:00:00").param("d", day).update();
    }

    long membership(int center, Long bundle, LocalDate from, LocalDate to) {
        return insert("insert into memberships (center_id, center_user_id, name, months, price, started_on, ended_on, bundle_id) values (" + centers.get(center) + ", " + centerUsers.get(center)
                + ", '통합', 3, 0, '" + from + "', '" + to + "', " + bundle + ")");
    }

    String call(MockHttpServletRequestBuilder request, int center, int status) throws Exception {
        var response = mvc.perform(request.header("X-Center-Id", centers.get(center)).header("Authorization", "Bearer " + jwt.issue(AccountType.USER, user, "http://x/"))
                .header("X-Real-IP", "10.9.6." + IP.getAndIncrement())).andReturn().getResponse();
        String body = response.getContentAsString(StandardCharsets.UTF_8);
        assertEquals(status, response.getStatus(), body);
        return body;
    }

    Object growth(int center, String field) throws Exception {
        return JsonPath.read(call(get("/api/growth"), center, 200), "$.data." + field);
    }

    String checkIn(int center) throws Exception {
        return call(post("/api/check-ins").contentType(MediaType.APPLICATION_JSON).content("{\"check_in_code\":\"qr-" + center + "\"}"), center, 200);
    }

    @Test
    void bundleBranchesShareTheStreakButAnUnlinkedBranchDoesNot() throws Exception {
        LocalDate from = monday.minusWeeks(2);
        long sale = membership(0, null, from, today.plusMonths(3));
        jdbc.sql("update memberships set bundle_id = id where id = :id").param("id", sale).update();
        membership(1, sale, from, today.plusMonths(3));
        for (int week = 2; week >= 1; week--) {
            attend(0, monday.minusWeeks(week));
            attend(0, monday.minusWeeks(week).plusDays(1));
            attend(1, monday.minusWeeks(week).plusDays(1));
            attend(1, monday.minusWeeks(week).plusDays(2));
        }
        // 통합권 시작 전의 다른 지점 출석, 통합권이 아닌 지점의 출석
        attend(1, monday.minusWeeks(4));
        for (int day = 0; day < 3; day++) {
            attend(2, monday.minusWeeks(3).plusDays(day));
        }

        for (int branch = 0; branch < 2; branch++) {
            assertEquals(2, growth(branch, "streak_weeks"), "지점 " + branch);
        }
        assertEquals(6, growth(0, "attendance_count"));
        assertEquals(0, growth(2, "streak_weeks"));
        assertEquals(3, growth(2, "attendance_count"));
        // 칭호의 누적 출석일은 모든 지점을 합친다
        assertEquals(10, growth(2, "title_days"));
        assertEquals("NOVICE", growth(2, "xp_title"));
    }

    @Test
    void theSameDayAtBothBranchesCountsOnceAndTitlesFollowAttendanceDays() throws Exception {
        LocalDate from = today.minusDays(10);
        long sale = membership(0, null, from, today.plusMonths(3));
        jdbc.sql("update memberships set bundle_id = id where id = :id").param("id", sale).update();
        membership(1, sale, from, today.plusMonths(3));
        attend(0, today.minusDays(2));
        attend(0, today.minusDays(1));

        String first = checkIn(0);
        assertEquals(1, (int) JsonPath.read(first, "$.data.reward.is_rewarded"), first);
        assertEquals(3, (int) JsonPath.read(first, "$.data.reward.title_days"), first);
        assertEquals("HELLINI", JsonPath.read(first, "$.data.reward.new_title"), first);
        assertEquals("NOVICE", JsonPath.read(first, "$.data.reward.goal_title"), first);
        assertEquals(4, (int) JsonPath.read(first, "$.data.reward.remaining_check_ins"), first);

        String second = checkIn(1);
        assertEquals(0, (int) JsonPath.read(second, "$.data.reward.is_rewarded"), second);
        assertEquals(3, (int) JsonPath.read(second, "$.data.reward.title_days"), second);
        assertNull(JsonPath.read(second, "$.data.reward.new_title"), second);
        assertEquals(10, growth(1, "xp"));
    }

    @Test
    void theStreakBonusIsGivenOnceWhenTheThirdDayIsReachedAcrossBothBranches() throws Exception {
        // 오늘이 그 주 3번째 출석이 되려면 이번 주에 지난 날이 이틀 있어야 해서 월, 화에는 건너뛴다
        assumeTrue(!today.isBefore(monday.plusDays(2)));
        long sale = membership(0, null, monday.minusWeeks(1), today.plusMonths(3));
        jdbc.sql("update memberships set bundle_id = id where id = :id").param("id", sale).update();
        membership(1, sale, monday.minusWeeks(1), today.plusMonths(3));
        for (int day = 0; day < 3; day++) {
            attend(0, monday.minusWeeks(1).plusDays(day));
        }
        attend(0, monday);
        attend(1, monday.plusDays(1));

        String first = checkIn(1);
        assertEquals(2, (int) JsonPath.read(first, "$.data.reward.bonus_weeks"), first);
        assertEquals(20, (int) JsonPath.read(first, "$.data.reward.bonus_xp"), first);
        String second = checkIn(0);
        assertNull(JsonPath.read(second, "$.data.reward.bonus_weeks"), second);
        assertEquals(30, growth(0, "xp"));
    }

    @Test
    void aTitleAlreadyEarnedWithXpIsKept() throws Exception {
        jdbc.sql("update users set kept_title = 'INTERMEDIATE' where id = :u").param("u", user).update();
        attend(0, today.minusDays(2));
        attend(0, today.minusDays(1));

        assertEquals("INTERMEDIATE", growth(0, "xp_title"));
        assertEquals(4, growth(0, "earned_title_count"));
        assertEquals("ADVANCED", growth(0, "goal_title"));
        assertEquals(48, growth(0, "remaining_check_ins"));
        call(patch("/api/growth/representative-title").contentType(MediaType.APPLICATION_JSON).content("{\"representative_title\":\"INTERMEDIATE\"}"), 0, 200);
        call(patch("/api/growth/representative-title").contentType(MediaType.APPLICATION_JSON).content("{\"representative_title\":\"ADVANCED\"}"), 0, 403);
    }
}
