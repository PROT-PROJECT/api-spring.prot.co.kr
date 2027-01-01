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
        jdbc.sql("delete from xp_histories where user_id in (:u)").param("u", users).update();
        jdbc.sql("delete from point_histories where center_id in (:c)").param("c", centers).update();
        jdbc.sql("delete from check_ins where center_id in (:c)").param("c", centers).update();
        for (String t : List.of("user_coupons", "coupons", "consent_records", "center_exercises", "memberships", "center_users", "center_subscriptions")) {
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
    void memberSeesTheSameCouponNumberTheOwnerChecks() throws Exception {
        insert("insert into center_users (center_id, user_id, name, contact, joined_on, linked_at) values (" + center + ", " + member + ", '회원', '01099990001', '2026-01-01', '" + now + "')");
        long id = userCoupon(center, LocalDate.now().plusDays(30).toString(), "2026-05-14 10:00:00");
        MockHttpServletResponse r = mvc.perform(get("/api/user-coupons?tab=available").header("X-Center-Id", center)
                .header("Authorization", "Bearer " + jwt.issue(AccountType.USER, member, "http://x/")).header("X-Real-IP", "10.9.8." + IP.getAndIncrement())).andReturn().getResponse();
        assertEquals(200, r.getStatus(), body(r));
        assertTrue(body(r).contains("\"code\":\"PT-0514-" + String.format("%04d", id) + "\""), body(r));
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
    void revokeGivesTheExchangedPointsBackOnce() throws Exception {
        insert("insert into center_users (center_id, user_id, name, contact, joined_on, linked_at) values (" + center + ", " + member + ", '회원', '01099990001', '2026-01-01', '" + now + "')");
        long id = userCoupon(center, LocalDate.now().plusDays(30).toString(), now);
        jdbc.sql("insert into point_histories (user_id, center_id, reason, point, remaining_point, user_coupon_id, created_at, updated_at) values (:u, :c, 'COUPON_EXCHANGE', -700, 0, :id, :n, :n)")
                .param("u", member).param("c", center).param("id", id).param("n", now).update();
        String revoke = "/api/owner/user-coupons/" + id + "/revoke";
        MockHttpServletResponse r = mine(patch(revoke).contentType("application/json").content("{\"reason\":\"사유\"}"));
        assertEquals(200, r.getStatus(), body(r));
        assertEquals(403, mine(patch(revoke).contentType("application/json").content("{\"reason\":\"사유\"}")).getStatus());
        assertEquals(1L, jdbc.sql("select count(*) from point_histories where user_coupon_id = :id and reason = 'COUPON_REFUND' and point = 700 and remaining_point = 700 and expires_on = :e")
                .param("id", id).param("e", kr.co.prot.api.point.PointWallet.expiresOn(LocalDate.now(java.time.ZoneId.of("Asia/Seoul")))).query(Long.class).single());
        assertEquals(1L, jdbc.sql("select count(*) from point_histories where user_coupon_id = :id and reason = 'COUPON_REFUND'").param("id", id).query(Long.class).single());
    }

    @Test
    void pointsEarnedOnLeapDayExpireOnMarchFirstLikePhp() {
        assertEquals(LocalDate.of(2029, 3, 1), kr.co.prot.api.point.PointWallet.expiresOn(LocalDate.of(2028, 2, 29)));
        assertEquals(LocalDate.of(2029, 2, 28), kr.co.prot.api.point.PointWallet.expiresOn(LocalDate.of(2028, 2, 28)));
        assertEquals(LocalDate.of(2028, 3, 1), kr.co.prot.api.point.PointWallet.expiresOn(LocalDate.of(2027, 3, 1)));
    }

    @Test
    void onlyOneOfManySimultaneousCouponUsesSucceeds() throws Exception {
        long id = userCoupon(center, LocalDate.now().plusDays(30).toString(), now);
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(6);
        java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
        List<java.util.concurrent.Future<Integer>> results = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            results.add(pool.submit(() -> {
                go.await();
                return mine(patch("/api/owner/user-coupons/" + id + "/use")).getStatus();
            }));
        }
        go.countDown();
        int ok = 0;
        int refused = 0;
        for (java.util.concurrent.Future<Integer> f : results) {
            int status = f.get();
            if (status == 200) {
                ok++;
            } else if (status == 403) {
                refused++;
            }
        }
        pool.shutdown();
        assertEquals(1, ok);
        assertEquals(5, refused);
    }

    @Test
    void theCenterSetCheckInPointIsWhatTheMemberEarns() throws Exception {
        String qr = "Q" + (System.nanoTime() % 100000000000L);
        jdbc.sql("update centers set check_in_code = :q where id = :c").param("q", qr).param("c", center).update();
        long second = insert("insert into users (name, contact, created_at, updated_at) values ('" + TAG + "', '01099990009', '" + now + "', '" + now + "')");
        users.add(second);
        int[] points = {250, 0};
        long[] members = {member, second};
        for (int i = 0; i < 2; i++) {
            long cu = insert("insert into center_users (center_id, user_id, name, contact, joined_on, linked_at, created_at, updated_at) values (" + center + ", " + members[i] + ", '회원', '0109999000" + i + "', '2026-01-01', '" + now + "', '" + now + "', '" + now + "')");
            insert("insert into memberships (center_id, center_user_id, name, months, price, started_on, ended_on, created_at, updated_at) values (" + center + ", " + cu + ", '일반', 1, 0, '" + LocalDate.now().minusDays(5) + "', '" + LocalDate.now().plusDays(30) + "', '" + now + "', '" + now + "')");
            jdbc.sql("update users set center_id = :c where id = :u").param("c", center).param("u", members[i]).update();
        }
        for (int i = 0; i < 2; i++) {
            assertEquals(200, mine(patch("/api/owner/center/point").contentType("application/json").content("{\"is_point_enabled\":1,\"check_in_point\":" + points[i] + "}")).getStatus());
            MockHttpServletResponse r = mvc.perform(post("/api/check-ins").contentType("application/json").content("{\"check_in_code\":\"" + qr + "\"}").header("X-Center-Id", center)
                    .header("Authorization", "Bearer " + jwt.issue(AccountType.USER, members[i], "http://x/")).header("X-Real-IP", "10.9.8." + IP.getAndIncrement())).andReturn().getResponse();
            assertEquals(200, r.getStatus(), body(r));
            assertTrue(body(r).contains("\"check_in_point\":" + points[i]) && body(r).contains("\"point_balance\":" + points[i]), body(r));
            long earned = jdbc.sql("select coalesce(sum(point), 0) from point_histories where user_id = :u and center_id = :c").param("u", members[i]).param("c", center).query(Long.class).single();
            assertEquals(points[i], earned);
        }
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
        // 분류는 이 센터에만 바뀌고, 안 보내면 그대로다. 목록에 없는 분류는 거절
        assertEquals(200, mine(patch("/api/owner/center-exercises/" + b).contentType("application/json").content("{\"quantity\":4,\"part\":\"BACK\"}")).getStatus());
        assertEquals(200, mine(patch("/api/owner/center-exercises/" + b).contentType("application/json").content("{\"quantity\":4}")).getStatus());
        assertEquals(422, mine(patch("/api/owner/center-exercises/" + b).contentType("application/json").content("{\"quantity\":4,\"part\":\"LEG\"}")).getStatus());
        // 이름은 글자만 받는다
        assertEquals(422, mine(patch("/api/owner/center-exercises/" + b).contentType("application/json").content("{\"quantity\":4,\"name\":5}")).getStatus());
        String back = body(mine(get("/api/owner/exercises?ownership=owned&part=BACK&word=" + TAG)));
        assertTrue(back.contains("\"part\":\"BACK\"") && back.contains("\"default_part\":\"LEGS\"") && back.contains("\"total_quantity\":4"), back);
        assertEquals("LEGS", jdbc.sql("select part from exercises where id = :e").param("e", b).query(String.class).single());
        // 트레이너의 운동 추가 목록도 같은 분류를 쓴다
        long trainer = insert("insert into trainers (name, gender, trainer_code, contact) values ('" + TAG + "', 'MALE', 'QXE01', '01099990120')");
        try {
            insert("insert into center_trainers (center_id, trainer_id, status, joined_on) values (" + center + ", " + trainer + ", 'ACTIVE', curdate())");
            MockHttpServletResponse picker = mvc.perform(get("/api/trainer/exercises?part=BACK&word=" + TAG).header("X-Center-Id", center)
                    .header("Authorization", "Bearer " + jwt.issue(AccountType.TRAINER, trainer, "http://x/")).header("X-Real-IP", "10.9.8." + IP.getAndIncrement())).andReturn().getResponse();
            assertEquals(200, picker.getStatus(), body(picker));
            assertTrue(body(picker).contains(TAG + "b") && !body(picker).contains(TAG + "a") && body(picker).contains("\"part\":\"BACK\""), body(picker));
        } finally {
            jdbc.sql("delete from center_trainers where trainer_id = :t").param("t", trainer).update();
            jdbc.sql("delete from trainers where id = :t").param("t", trainer).update();
        }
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
        assertTrue(out.contains("\"status\":\"NEED_REQUEST\"") && out.contains("\"status\":\"ALREADY\"") && out.contains("\"status\":\"LINKED\"") && !out.contains("NO_ACCOUNT") && !out.contains("NEED_CONSENT"), out);
        // 가입하지 않은 번호와 동의하지 않은 번호는 응답이 같아 가입 여부를 알 수 없다
        assertEquals(3, out.split("\"status\":\"NEED_REQUEST\",\"message\":\"바로 연동할 수 없어요. 연동 요청 문자를 보내 주세요.\"", -1).length - 1, out);
        // 다시 눌러도 같은 결과 (이미 연동으로 센다)
        out = body(mine(post("/api/owner/center-users/link-now").contentType("application/json").content("{\"ids\":[" + linkable + "]}")));
        assertTrue(out.contains("\"linked_count\":0") && out.contains("\"status\":\"ALREADY\""), out);
    }

    @Test
    void rosterLinkingChecksTheName() throws Exception {
        long row = rosterRow(center, "다른 이름", "01099990111");
        MockHttpServletResponse saved = mine(patch("/api/owner/center-users/" + row).contentType("application/json").content("{\"name\":\"다른 이름\",\"contact\":\"01099990001\"}"));
        assertEquals(200, saved.getStatus(), body(saved));
        consent(member, center, false);
        String now = body(mine(post("/api/owner/center-users/link-now").contentType("application/json").content("{\"ids\":[" + row + "]}")));
        assertTrue(now.contains("\"status\":\"NEED_REQUEST\""), now);
        MockHttpServletRequestBuilder join = post("/api/center-users").contentType("application/json").content("{\"center_id\":" + center + ",\"agrees\":{\"third_party\":true}}")
                .header("Authorization", "Bearer " + jwt.issue(AccountType.USER, member, "http://x/")).header("X-Real-IP", "10.9.8." + IP.getAndIncrement());
        String refused = body(mvc.perform(join).andReturn().getResponse());
        assertTrue(refused.contains("등록된 이름과 달라"), refused);
        assertEquals(1, jdbc.sql("select count(*) from center_users where center_id = :c and contact = '01099990001' and deleted_at is null and user_id is null").param("c", center).query(Long.class).single());
        // 헬스장이 이름을 고치면 이어진다
        assertEquals(200, mine(patch("/api/owner/center-users/" + row).contentType("application/json").content("{\"name\":\"" + TAG + "\",\"contact\":\"01099990001\"}")).getStatus());
        MockHttpServletResponse joined = mvc.perform(join).andReturn().getResponse();
        assertEquals(200, joined.getStatus(), body(joined));
        assertEquals(member, jdbc.sql("select user_id from center_users where id = :id").param("id", row).query(Long.class).single());
    }

    @Test
    void linkNowLeavesARosterRowThatAnotherAccountWithdrawnFromAlone() throws Exception {
        consent(member, center, false);
        long row = rosterRow(center, "철회 뒤 남은 행", "01099990001");
        long original = insert("insert into users (name, contact, created_at, updated_at) values ('" + TAG + "', '01099990077', '" + now + "', '" + now + "')");
        users.add(original);
        jdbc.sql("update center_users set withdrawn_user_id = :u where id = :id").param("u", original).param("id", row).update();
        String out = body(mine(post("/api/owner/center-users/link-now").contentType("application/json").content("{\"ids\":[" + row + "]}")));
        assertTrue(out.contains("\"status\":\"NEED_REQUEST\"") && out.contains("\"linked_count\":0"), out);
        assertTrue(jdbc.sql("select user_id from center_users where id = :id").param("id", row).query().listOfRows().get(0).get("user_id") == null);
        // 원래 계정이면 이어받고 표시를 지운다
        jdbc.sql("update center_users set withdrawn_user_id = :u where id = :id").param("u", member).param("id", row).update();
        out = body(mine(post("/api/owner/center-users/link-now").contentType("application/json").content("{\"ids\":[" + row + "]}")));
        assertTrue(out.contains("\"status\":\"LINKED\""), out);
        assertTrue(jdbc.sql("select withdrawn_user_id from center_users where id = :id").param("id", row).query().listOfRows().get(0).get("withdrawn_user_id") == null);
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
