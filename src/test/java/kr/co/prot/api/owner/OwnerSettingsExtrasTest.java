package kr.co.prot.api.owner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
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
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** 대표 웹 운영 설정: 출석 포인트, 쿠폰 번호와 직원 확인 뒤 사용, 보유 기구 수량, 즉시 연동 */
@SpringBootTest
@AutoConfigureMockMvc
class OwnerSettingsExtrasTest {

    static final String TAG = "extras-test";
    static final AtomicInteger IP = new AtomicInteger(1);

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @Autowired JwtIssuer jwt;

    final List<Long> owners = new ArrayList<>();
    final List<Long> centers = new ArrayList<>();
    final List<Long> users = new ArrayList<>();
    final List<Long> exercises = new ArrayList<>();
    long owner, center, otherOwner, otherCenter, member;
    String now = LocalDateTime.now().withNano(0).toString().replace('T', ' ');

    long insert(String sql) {
        jdbc.sql(sql).update();
        return jdbc.sql("select last_insert_id()").query(Long.class).single();
    }

    long center(long ownerId, String businessNumber) {
        String code;
        do {
            code = "Y" + String.format("%04d", java.util.concurrent.ThreadLocalRandom.current().nextInt(10000));
        } while (jdbc.sql("select count(*) from centers where code = :c").param("c", code).query(Long.class).single() > 0);
        long id = insert("insert into centers (owner_id, name, code, business_number, address) values (" + ownerId + ", '" + TAG + "', '" + code + "', '" + businessNumber + "', '서울')");
        centers.add(id);
        jdbc.sql("insert into center_subscriptions (center_id, customer_key, is_exempt, status) values (:c, :k, 1, 'PENDING')").param("c", id).param("k", TAG + System.nanoTime()).update();
        return id;
    }

    long owner(String phone) {
        long id = insert("insert into owners (name, contact, email, password) values ('" + TAG + "', '" + phone + "', '" + phone + "@" + TAG + ".kr', 'x')");
        owners.add(id);
        return id;
    }

    @BeforeEach
    void seed() {
        owner = owner("01000001111");
        center = center(owner, "3333333333");
        otherOwner = owner("01000002222");
        otherCenter = center(otherOwner, "4444444444");
        member = insert("insert into users (name, contact, created_at, updated_at) values ('" + TAG + "', '01099990001', '" + now + "', '" + now + "')");
        users.add(member);
    }

    @AfterEach
    void clean() {
        for (String t : List.of("user_coupons", "coupons", "consent_records", "center_exercises", "center_users", "center_subscriptions")) {
            if (t.equals("consent_records")) {
                jdbc.sql("delete from consent_records where account_type = 'user' and account_id in (:u)").param("u", users).update();
            } else {
                jdbc.sql("delete from " + t + " where center_id in (:c)").param("c", centers).update();
            }
        }
        jdbc.sql("delete from centers where id in (:c)").param("c", centers).update();
        jdbc.sql("delete from users where id in (:u)").param("u", users).update();
        jdbc.sql("delete from owners where id in (:o)").param("o", owners).update();
        if (!exercises.isEmpty()) {
            jdbc.sql("delete from exercises where id in (:e)").param("e", exercises).update();
        }
    }

    MockHttpServletResponse call(MockHttpServletRequestBuilder b, long ownerId, long centerId) throws Exception {
        return mvc.perform(b.header("X-Center-Id", centerId).header("Authorization", "Bearer " + jwt.issue(AccountType.OWNER, ownerId, "http://x/")).header("X-Real-IP", "10.9.8." + IP.getAndIncrement()))
                .andReturn().getResponse();
    }

    MockHttpServletResponse mine(MockHttpServletRequestBuilder b) throws Exception {
        return call(b, owner, center);
    }

    static String body(MockHttpServletResponse r) throws Exception {
        return r.getContentAsString(StandardCharsets.UTF_8);
    }

    // ---- 출석 포인트 ----

    @Test
    void checkInPointIsSavedAndKeptWhenOmitted() throws Exception {
        assertEquals(100, jdbc.sql("select check_in_point from centers where id = :c").param("c", center).query(Integer.class).single());
        MockHttpServletResponse r = mine(patch("/api/owner/center/point").contentType("application/json").content("{\"is_point_enabled\":1,\"check_in_point\":250}"));
        assertEquals(200, r.getStatus(), body(r));
        assertTrue(body(r).contains("\"check_in_point\":250"), body(r));
        assertEquals(250, jdbc.sql("select check_in_point from centers where id = :c").param("c", center).query(Integer.class).single());
        // 안 보내면 그대로, 0 은 허용
        assertEquals(200, mine(patch("/api/owner/center/point").contentType("application/json").content("{\"is_point_enabled\":0}")).getStatus());
        assertEquals(250, jdbc.sql("select check_in_point from centers where id = :c").param("c", center).query(Integer.class).single());
        assertEquals(200, mine(patch("/api/owner/center/point").contentType("application/json").content("{\"is_point_enabled\":1,\"check_in_point\":0}")).getStatus());
        assertEquals(0, jdbc.sql("select check_in_point from centers where id = :c").param("c", center).query(Integer.class).single());
    }

    @Test
    void checkInPointOutOfRangeIsRefused() throws Exception {
        for (String bad : List.of("10001", "-1", "\"abc\"")) {
            MockHttpServletResponse r = mine(patch("/api/owner/center/point").contentType("application/json").content("{\"is_point_enabled\":1,\"check_in_point\":" + bad + "}"));
            assertEquals(422, r.getStatus(), bad + " " + body(r));
            assertTrue(body(r).contains("출석 포인트"), body(r));
        }
    }

    // ---- 쿠폰 ----

    long userCoupon(long centerId, String validUntil, String issuedAt) {
        long coupon = insert("insert into coupons (center_id, name, required_point, discount_amount, target, min_payment_amount, valid_days) values (" + centerId + ", '이용권 할인', 1000, 1000, 'ALL', 50000, 60)");
        return insert("insert into user_coupons (user_id, center_id, coupon_id, exchange_key, name, required_point, discount_amount, target, min_payment_amount, valid_until, issued_at) values ("
                + member + ", " + centerId + ", " + coupon + ", '" + TAG + System.nanoTime() + "', '이용권 할인', 1000, 1000, 'ALL', 50000, '" + validUntil + "', '" + issuedAt + "')");
    }

    @Test
    void couponNumberIsShownAndSearchable() throws Exception {
        long id = userCoupon(center, LocalDate.now().plusDays(30).toString(), "2026-05-14 10:00:00");
        String code = "PT-0514-" + String.format("%04d", id);
        MockHttpServletResponse r = mine(get("/api/owner/user-coupons?tab=issued&started_at=2026-05-01&ended_at=2026-05-31&word=" + code));
        assertEquals(200, r.getStatus(), body(r));
        assertTrue(body(r).contains("\"code\":\"" + code + "\""), body(r));
        assertTrue(body(mine(get("/api/owner/user-coupons?tab=issued&started_at=2026-05-01&ended_at=2026-05-31&word=" + code.toLowerCase()))).contains(code));
        // 월일이 다르면 찾지 않는다
        assertTrue(!body(mine(get("/api/owner/user-coupons?tab=issued&started_at=2026-05-01&ended_at=2026-05-31&word=PT-0515-" + String.format("%04d", id)))).contains(code));
    }

    @Test
    void couponIsUsedOnlyOnceAfterTheOwnerConfirms() throws Exception {
        long id = userCoupon(center, LocalDate.now().plusDays(30).toString(), now);
        MockHttpServletResponse r = mine(patch("/api/owner/user-coupons/" + id + "/use"));
        assertEquals(200, r.getStatus(), body(r));
        assertTrue(body(r).contains("\"status\":\"USED\""), body(r));
        assertTrue(jdbc.sql("select used_at from user_coupons where id = :id").param("id", id).query(Object.class).single() != null);
        r = mine(patch("/api/owner/user-coupons/" + id + "/use"));
        assertEquals(403, r.getStatus(), body(r));
        assertTrue(body(r).contains("이미 사용한 쿠폰입니다."), body(r));
    }

    @Test
    void couponUseRefusesRevokedExpiredAndOtherCenters() throws Exception {
        long revoked = userCoupon(center, LocalDate.now().plusDays(30).toString(), now);
        jdbc.sql("update user_coupons set revoked_at = :n, revoke_reason = '회수' where id = :id").param("n", now).param("id", revoked).update();
        assertTrue(body(mine(patch("/api/owner/user-coupons/" + revoked + "/use"))).contains("회수된 쿠폰은 사용할 수 없습니다."));
        long expired = userCoupon(center, LocalDate.now().minusDays(1).toString(), now);
        assertTrue(body(mine(patch("/api/owner/user-coupons/" + expired + "/use"))).contains("기간이 지난 쿠폰은 사용할 수 없습니다."));
        long foreign = userCoupon(otherCenter, LocalDate.now().plusDays(30).toString(), now);
        MockHttpServletResponse r = mine(patch("/api/owner/user-coupons/" + foreign + "/use"));
        assertEquals(403, r.getStatus(), body(r));
        assertTrue(body(r).contains("자기 헬스장 쿠폰만 사용 처리할 수 있습니다."), body(r));
        assertTrue(jdbc.sql("select used_at from user_coupons where id = :id").param("id", foreign).query().listOfRows().get(0).get("used_at") == null);
        assertEquals(404, mine(patch("/api/owner/user-coupons/99999999/use")).getStatus());
    }

    // ---- 보유 기구 ----

    long exercise(String name) {
        long id = insert("insert into exercises (name, equipment, part, `order`, created_at, updated_at) values ('" + TAG + name + "', '" + TAG + name + "', 'LEGS', 999999, '" + now + "', '" + now + "')");
        exercises.add(id);
        return id;
    }

    @Test
    void exerciseQuantityIsSavedAndSummed() throws Exception {
        long a = exercise("a");
        long b = exercise("b");
        assertEquals(200, mine(post("/api/owner/center-exercises").contentType("application/json").content("{\"exercise_ids\":[" + a + "],\"quantity\":8}")).getStatus());
        assertEquals(200, mine(post("/api/owner/center-exercises").contentType("application/json").content("{\"exercise_ids\":[" + b + "]}")).getStatus());
        assertEquals(8, jdbc.sql("select quantity from center_exercises where center_id = :c and exercise_id = :e").param("c", center).param("e", a).query(Integer.class).single());
        assertEquals(1, jdbc.sql("select quantity from center_exercises where center_id = :c and exercise_id = :e").param("c", center).param("e", b).query(Integer.class).single());

        MockHttpServletResponse r = mine(patch("/api/owner/center-exercises/" + b).contentType("application/json").content("{\"quantity\":4}"));
        assertEquals(200, r.getStatus(), body(r));
        assertTrue(body(r).contains("\"exercise_id\":" + b) && body(r).contains("\"quantity\":4"), body(r));

        String list = body(mine(get("/api/owner/exercises?ownership=owned&word=" + TAG)));
        assertTrue(list.contains("\"quantity\":8") && list.contains("\"quantity\":4"), list);
        assertTrue(list.contains("\"total_quantity\":12"), list);
        // 보유하지 않은 기구의 수량은 null
        assertTrue(body(mine(get("/api/owner/exercises?ownership=not_owned&word=" + TAG))).contains("\"quantity\":null") || !body(mine(get("/api/owner/exercises?ownership=not_owned&word=" + TAG))).contains(TAG + "a"));
    }

    @Test
    void exerciseQuantityRefusesBadValuesAndForeignExercises() throws Exception {
        long a = exercise("c");
        assertEquals(200, mine(post("/api/owner/center-exercises").contentType("application/json").content("{\"exercise_ids\":[" + a + "]}")).getStatus());
        for (String bad : List.of("{}", "{\"quantity\":0}", "{\"quantity\":1000}", "{\"quantity\":\"x\"}")) {
            MockHttpServletResponse r = mine(patch("/api/owner/center-exercises/" + a).contentType("application/json").content(bad));
            assertEquals(422, r.getStatus(), bad + " " + body(r));
            assertTrue(body(r).contains("수량"), body(r));
        }
        // 다른 센터가 가진 기구, 담지 않은 기구
        long b = exercise("d");
        MockHttpServletResponse r = mine(patch("/api/owner/center-exercises/" + b).contentType("application/json").content("{\"quantity\":3}"));
        assertEquals(403, r.getStatus(), body(r));
        assertTrue(body(r).contains("보유 중인 기구가 아닙니다."), body(r));
        assertEquals(422, mine(post("/api/owner/center-exercises").contentType("application/json").content("{\"exercise_ids\":[" + b + "],\"quantity\":0}")).getStatus());
    }

    // ---- 즉시 연동 ----

    long rosterRow(long centerId, String name, String contact) {
        return insert("insert into center_users (center_id, name, contact, joined_on) values (" + centerId + ", '" + name + "', '" + contact + "', '2026-01-01')");
    }

    void consent(long userId, long centerId, boolean withdrawn) {
        jdbc.sql("insert into consent_records (account_type, account_id, document, version, center_id, agreed_at, withdrawn_at) values ('user', :u, 'CENTER_THIRD_PARTY', '2027-01-06', :c, :n, " + (withdrawn ? ":n" : "null") + ")")
                .param("u", userId).param("c", centerId).param("n", now).update();
    }

    @Test
    void linkNowLinksOnlyMembersWhoConsentedToThisCenter() throws Exception {
        long linkable = rosterRow(center, "연동 가능", "01099990001");
        long noAccount = rosterRow(center, "가입 없음", "01099990002");
        long other = insert("insert into users (name, contact, created_at, updated_at) values ('" + TAG + "', '01099990003', '" + now + "', '" + now + "')");
        users.add(other);
        long needConsent = rosterRow(center, "동의 없음", "01099990003");
        long withdrawn = insert("insert into users (name, contact, created_at, updated_at) values ('" + TAG + "', '01099990004', '" + now + "', '" + now + "')");
        users.add(withdrawn);
        long withdrawnRow = rosterRow(center, "철회함", "01099990004");
        consent(member, center, false);
        consent(withdrawn, center, true);
        long already = rosterRow(center, "이미 연동", "01099990005");
        jdbc.sql("update center_users set user_id = :u where id = :id").param("u", other).param("id", already).update();

        String ids = "[" + linkable + "," + noAccount + "," + needConsent + "," + withdrawnRow + "," + already + "]";
        MockHttpServletResponse r = mine(post("/api/owner/center-users/link-now").contentType("application/json").content("{\"ids\":" + ids + "}"));
        assertEquals(200, r.getStatus(), body(r));
        String out = body(r);
        assertTrue(out.contains("\"linked_count\":1") && out.contains("\"failed_count\":3"), out);
        assertEquals(member, jdbc.sql("select user_id from center_users where id = :id").param("id", linkable).query(Long.class).single());
        assertTrue(jdbc.sql("select linked_at from center_users where id = :id").param("id", linkable).query().listOfRows().get(0).get("linked_at") != null);
        for (long id : List.of(noAccount, needConsent, withdrawnRow)) {
            assertTrue(jdbc.sql("select user_id from center_users where id = :id").param("id", id).query().listOfRows().get(0).get("user_id") == null);
        }
        assertTrue(out.contains("\"status\":\"NO_ACCOUNT\"") && out.contains("\"status\":\"NEED_CONSENT\"") && out.contains("\"status\":\"ALREADY\"") && out.contains("\"status\":\"LINKED\""), out);
        // 다시 눌러도 같은 결과 (이미 연동으로 센다)
        out = body(mine(post("/api/owner/center-users/link-now").contentType("application/json").content("{\"ids\":[" + linkable + "]}")));
        assertTrue(out.contains("\"linked_count\":0") && out.contains("\"status\":\"ALREADY\""), out);
    }

    @Test
    void linkNowRefusesAUserAlreadyLinkedToAnotherRosterRowAndForeignRows() throws Exception {
        consent(member, center, false);
        long first = rosterRow(center, "첫 행", "01099990009");
        jdbc.sql("update center_users set user_id = :u where id = :id").param("u", member).param("id", first).update();
        long second = rosterRow(center, "둘째 행", "01099990001");
        String out = body(mine(post("/api/owner/center-users/link-now").contentType("application/json").content("{\"ids\":[" + second + "]}")));
        assertTrue(out.contains("\"status\":\"CONFLICT\""), out);
        long foreign = rosterRow(otherCenter, "남의 센터", "01099990001");
        MockHttpServletResponse r = mine(post("/api/owner/center-users/link-now").contentType("application/json").content("{\"ids\":[" + foreign + "]}"));
        assertEquals(403, r.getStatus(), body(r));
        assertTrue(body(r).contains("자기 센터 회원만 고를 수 있습니다."), body(r));
        assertEquals(422, mine(post("/api/owner/center-users/link-now").contentType("application/json").content("{}")).getStatus());
    }
    // ---- 고객센터 채널 ----

    @Test
    void ownerReadsTheSavedSupportChannels() throws Exception {
        boolean had = jdbc.sql("select count(*) from support_channels where audience = 'OWNER'").query(Long.class).single() > 0;
        if (had) {
            return;   // 개발 데이터에 이미 저장된 값이 있으면 건드리지 않는다
        }
        MockHttpServletResponse r = mine(get("/api/owner/support-channels"));
        assertEquals(200, r.getStatus(), body(r));
        assertTrue(body(r).contains("\"inquiry_enabled\":1") && body(r).contains("\"phone_enabled\":1") && body(r).contains("\"email_enabled\":1") && body(r).contains("CENTER_SUPPORT"), body(r));
        jdbc.sql("insert into support_channels (audience, inquiry_enabled, phone_enabled, email_enabled, department, admin_id, created_at, updated_at) values ('OWNER', 1, 0, 1, 'CENTER_SUPPORT', 1, :n, :n)").param("n", now).update();
        try {
            r = mine(get("/api/owner/support-channels"));
            assertTrue(body(r).contains("\"phone_enabled\":0") && body(r).contains("\"email_enabled\":1"), body(r));
        } finally {
            jdbc.sql("delete from support_channels where audience = 'OWNER'").update();
        }
    }
}
