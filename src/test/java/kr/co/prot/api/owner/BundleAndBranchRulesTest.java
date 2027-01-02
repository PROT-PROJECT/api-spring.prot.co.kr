package kr.co.prot.api.owner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CompletableFuture;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import kr.co.prot.api.auth.AccountType;
import kr.co.prot.api.auth.JwtIssuer;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.PtPeriod;
import kr.co.prot.api.pause.MembershipPauseService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/** 통합 회원권(두 지점이 같은 기간의 회원권), 해지·환불 진행 기록, 지점 규정(여러 이용권 휴회, 환불 규정) */
@SpringBootTest
@AutoConfigureMockMvc
class BundleAndBranchRulesTest {

    static final AtomicInteger IP = new AtomicInteger(1);
    static final JsonMapper JSON = JsonMapper.builder().build();
    static final String TAG = "bundle-test";
    static final String ALLOWED = "{\"is_allowed\":1}";

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @Autowired JwtIssuer jwt;
    @Autowired MembershipPauseService pauses;
    @Autowired TransactionTemplate tx;

    final LocalDate today = LocalDate.now(Dates.SEOUL);
    final String now = LocalDateTime.now(Dates.SEOUL).withNano(0).toString().replace('T', ' ');
    long owner;
    long other;
    long centerA;
    long centerB;
    long centerX;
    long admin;
    long productBundle;
    long productPlain;
    long trainer;

    long insert(String sql) {
        jdbc.sql(sql).update();
        return jdbc.sql("select last_insert_id()").query(Long.class).single();
    }

    /** centers.code 는 5자. 이미 있는 값과 겹치지 않게 뽑는다 */
    String freeCode() {
        while (true) {
            String code = "Z" + (int) (Math.random() * 9000 + 1000);
            if (jdbc.sql("select count(*) from centers where code = :c").param("c", code).query(Long.class).single() == 0) {
                return code;
            }
        }
    }

    long center(long ownerId) {
        long c = insert("insert into centers (address, business_number, code, name, owner_id, check_in_code, created_at, updated_at) values ('주소', '1', '" + freeCode() + "', '" + TAG + "', " + ownerId + ", 'QR" + System.nanoTime() + "', '" + now + "', '" + now + "')");
        insert("insert into center_subscriptions (center_id, is_exempt, status, customer_key, created_at, updated_at) values (" + c + ", 1, 'ACTIVE', '" + TAG + System.nanoTime() + "', '" + now + "', '" + now + "')");
        return c;
    }

    @BeforeEach
    void seed() {
        clean();
        owner = insert("insert into owners (contact, email, name, password, created_at, updated_at) values ('0100000" + (int) (Math.random() * 9000 + 1000) + "', '" + TAG + System.nanoTime() + "@t.kr', '" + TAG + "', 'x', '" + now + "', '" + now + "')");
        other = insert("insert into owners (contact, email, name, password, created_at, updated_at) values ('0100001" + (int) (Math.random() * 9000 + 1000) + "', '" + TAG + System.nanoTime() + "@t.kr', '" + TAG + "-x', 'x', '" + now + "', '" + now + "')");
        centerA = center(owner);
        centerB = center(owner);
        centerX = center(other);
        jdbc.sql("update owners set center_id = " + centerA + " where id = " + owner).update();
        admin = insert("insert into admins (email, name, password, role, created_at, updated_at) values ('" + TAG + System.nanoTime() + "@t.kr', '" + TAG + "', 'x', 'SUPER', '" + now + "', '" + now + "')");
        trainer = insert("insert into trainers (name, trainer_code, created_at, updated_at) values ('" + TAG + "', 'B" + (int) (Math.random() * 9000 + 1000) + "', '" + now + "', '" + now + "')");
        productBundle = insert("insert into membership_products (center_id, name, months, price, partner_center_id, pause_rule, `order`, created_at, updated_at) values (" + centerA + ", '통합 1개월', 1, 100000, " + centerB + ", '" + ALLOWED + "', 1, '" + now + "', '" + now + "')");
        productPlain = insert("insert into membership_products (center_id, name, months, price, pause_rule, `order`, created_at, updated_at) values (" + centerA + ", '일반 1개월', 1, 50000, '" + ALLOWED + "', 2, '" + now + "', '" + now + "')");
    }

    @AfterEach
    void clean() {
        String mine = "select id from centers where name like '" + TAG + "%'";
        jdbc.sql("delete from member_contracts where center_id in (" + mine + ")").update();
        jdbc.sql("delete from product_contracts where center_id in (" + mine + ")").update();
        jdbc.sql("delete from refund_records where payment_id in (select id from payments where center_id in (" + mine + "))").update();
        jdbc.sql("delete from check_ins where center_id in (" + mine + ")").update();
        jdbc.sql("delete from payments where center_id in (" + mine + ")").update();
        jdbc.sql("delete from membership_pauses where center_id in (" + mine + ")").update();
        jdbc.sql("delete from memberships where center_id in (" + mine + ")").update();
        jdbc.sql("delete from lessons where center_id in (" + mine + ")").update();
        jdbc.sql("delete from pt_booking_orders where center_id in (" + mine + ")").update();
        jdbc.sql("delete from pt_bookings where center_id in (" + mine + ")").update();
        jdbc.sql("delete from pt_tickets where center_id in (" + mine + ")").update();
        jdbc.sql("delete from pt_products where center_id in (" + mine + ")").update();
        jdbc.sql("delete from availabilities where center_id in (" + mine + ")").update();
        jdbc.sql("delete from trainer_users where trainer_id in (select id from trainers where name = '" + TAG + "')").update();
        jdbc.sql("delete from center_trainers where center_id in (" + mine + ")").update();
        jdbc.sql("delete from center_users where center_id in (" + mine + ")").update();
        jdbc.sql("delete from membership_products where center_id in (" + mine + ")").update();
        jdbc.sql("delete from center_subscriptions where center_id in (" + mine + ")").update();
        jdbc.sql("update owners set center_id = null where name like '" + TAG + "%'").update();
        jdbc.sql("delete from centers where name like '" + TAG + "%'").update();
        jdbc.sql("delete from owners where name like '" + TAG + "%'").update();
        for (String t : new String[] {"xp_histories", "point_histories"}) {
            jdbc.sql("delete from " + t + " where user_id in (select id from users where name = '" + TAG + "')").update();
        }
        jdbc.sql("delete from users where name = '" + TAG + "'").update();
        jdbc.sql("delete from notifications where account_type = 'trainer' and account_id in (select id from trainers where name = '" + TAG + "')").update();
        jdbc.sql("delete from trainers where name = '" + TAG + "'").update();
        jdbc.sql("delete from admins where name = '" + TAG + "'").update();
    }

    MockHttpServletRequestBuilder asOwner(MockHttpServletRequestBuilder b, long ownerId, long center, String body) {
        b.header("Authorization", "Bearer " + jwt.issue(AccountType.OWNER, ownerId, "http://x/")).header("X-Real-IP", "10.9.9." + IP.getAndIncrement()).header("X-Center-Id", String.valueOf(center));
        return body == null ? b : b.contentType("application/json").content(body);
    }

    MockHttpServletRequestBuilder asOwner(MockHttpServletRequestBuilder b, long center, String body) {
        return asOwner(b, owner, center, body);
    }

    MockHttpServletRequestBuilder asAdmin(MockHttpServletRequestBuilder b, String body) {
        b.header("Authorization", "Bearer " + jwt.issue(AccountType.ADMIN, admin, "http://x/")).header("X-Real-IP", "10.9.9." + IP.getAndIncrement());
        return body == null ? b : b.contentType("application/json").content(body);
    }

    @SuppressWarnings("unchecked")
    Map<String, Object> call(MockHttpServletRequestBuilder b, int expected) throws Exception {
        var res = mvc.perform(b).andReturn().getResponse();
        String s = res.getContentAsString(StandardCharsets.UTF_8);
        assertEquals(expected, res.getStatus(), s);
        return s.isEmpty() ? Map.of() : JSON.readValue(s, Map.class);
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> data(Map<String, Object> res) {
        return (Map<String, Object>) res.get("data");
    }

    static long num(Object v) {
        return ((Number) v).longValue();
    }

    String saleBody(String name, String contact, long product, boolean consent) {
        return "{\"name\":\"" + name + "\",\"contact\":\"" + contact + "\",\"membership_product_id\":" + product + ",\"method\":\"CARD\"" + (consent ? ",\"partner_consent\":true" : "") + "}";
    }

    /** 판매 지점(A)에 회원을 등록하며 통합 회원권을 판다. 센터 A 의 명부 행 id */
    long sell(String contact) throws Exception {
        return num(data(call(asOwner(post("/api/owner/center-users"), centerA, saleBody("홍길동", contact, productBundle, true)), 200)).get("id"));
    }

    List<Map<String, Object>> memberships(long centerUserId) {
        return jdbc.sql("select * from memberships where center_user_id = :c order by id").param("c", centerUserId).query().listOfRows();
    }

    long partnerRow(String contact) {
        return jdbc.sql("select id from center_users where center_id = :c and contact = :ct and deleted_at is null order by id limit 1").param("c", centerB).param("ct", contact).query(Long.class).single();
    }

    // ---- 휴회 때 대기 신청 ----

    @Test
    void pauseCancelsRequestsWithoutTicketButLeavesPaidOnes() throws Exception {
        long cu = num(data(call(asOwner(post("/api/owner/center-users"), centerA, saleBody("홍길동", "01091230001", productPlain, false)), 200)).get("id"));
        long unpaid = waitingRequest(cu, 2);
        long paid = waitingRequest(cu, 3);
        insert("insert into payments (center_id, center_user_id, pt_booking_id, product_name, amount, method, status, paid_at, created_at, updated_at) values (" + centerA + ", " + cu + ", " + paid + ", 'PT 1회권', 1000, 'CARD', 'PAID', '" + now + "', '" + now + "', '" + now + "')");

        Map<String, Object> preview = data(call(asOwner(get("/api/owner/membership-pauses/preview?center_user_id=" + cu + "&started_on=" + today + "&ended_on=" + today.plusDays(6)), centerA, null), 200));
        assertEquals(1, ((List<?>) preview.get("cancellations")).size());
        approvePause(centerA, cu, 0);

        String canceled = jdbc.sql("select cancellations from membership_pauses where center_user_id = :c").param("c", cu).query(String.class).single();
        assertTrue(canceled.contains(today.plusDays(2) + " 10:00:00") && !canceled.contains(today.plusDays(3) + " 10:00:00"), canceled);
        String status = "select status from pt_bookings where id = :id";
        assertEquals("CANCELED", jdbc.sql(status).param("id", unpaid).query(String.class).single());
        assertEquals("PENDING", jdbc.sql(status).param("id", paid).query(String.class).single());
        assertEquals("PAID", jdbc.sql("select status from payments where pt_booking_id = :id").param("id", paid).query(String.class).single());
    }

    @Test
    void pauseCancelsFromTheFirstDayThroughTheLastDay() throws Exception {
        long cu = num(data(call(asOwner(post("/api/owner/center-users"), centerA, saleBody("홍길동", "01091230002", productPlain, false)), 200)).get("id"));
        long[] requests = {waitingRequest(cu, 1), waitingRequest(cu, 2), waitingRequest(cu, 8), waitingRequest(cu, 9)};
        approvePause(centerA, cu, 2);
        assertEquals(List.of("PENDING", "CANCELED", "CANCELED", "PENDING"), Arrays.stream(requests).mapToObj(this::bookingStatus).toList());
    }

    @Test
    void pauseCancelsAtThePartnerBranchOnlyOnDaysItCannotBeEntered() throws Exception {
        long seller = insert("insert into center_users (center_id, name, contact, joined_on, created_at, updated_at) values (" + centerA + ", '통합', '01091230003', '" + today + "', '" + now + "', '" + now + "')");
        long partner = insert("insert into center_users (center_id, name, contact, joined_on, created_at, updated_at) values (" + centerB + ", '통합', '01091230003', '" + today + "', '" + now + "', '" + now + "')");
        long sale = membershipRow(centerA, seller, today.plusDays(30));
        jdbc.sql("update memberships set bundle_id = id where id = :id").param("id", sale).update();
        jdbc.sql("update memberships set bundle_id = :b where id = :id").param("b", sale).param("id", membershipRow(centerB, partner, today.plusDays(30))).update();
        membershipRow(centerB, partner, today.plusDays(3));
        long[] requests = {waitingRequest(centerB, partner, 3), waitingRequest(centerB, partner, 4), waitingRequest(centerB, partner, 6), waitingRequest(centerB, partner, 7)};

        Map<String, Object> preview = data(call(asOwner(get("/api/owner/membership-pauses/preview?center_user_id=" + seller + "&started_on=" + today + "&ended_on=" + today.plusDays(6)), centerA, null), 200));
        assertEquals(2, ((List<?>) preview.get("cancellations")).size());
        approvePause(centerA, seller, 0);
        assertEquals(List.of("PENDING", "CANCELED", "CANCELED", "PENDING"), Arrays.stream(requests).mapToObj(this::bookingStatus).toList());
    }

    /** 수락은 신청 → 명부 순으로 잠근다. 휴회 승인이 명부를 먼저 잠그면 서로 기다리다 한쪽이 취소된다 */
    @Test
    void pauseApprovalAndAcceptingARequestDoNotDeadlock() throws Exception {
        long cu = num(data(call(asOwner(post("/api/owner/center-users"), centerA, saleBody("홍길동", "01091230004", productPlain, false)), 200)).get("id"));
        long booking = waitingRequest(cu, 2);
        CountDownLatch holding = new CountDownLatch(1);
        CompletableFuture<Void> accepting = CompletableFuture.runAsync(() -> tx.executeWithoutResult(status -> {
            jdbc.sql("select id from pt_bookings where id = :id for update").param("id", booking).query().listOfRows();
            holding.countDown();
            try {
                Thread.sleep(2000);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
            jdbc.sql("select id from center_users where id = :id for update").param("id", cu).query().listOfRows();
        }));
        assertTrue(holding.await(10, TimeUnit.SECONDS), "수락 쪽이 첫 잠금을 얻지 못했다");
        approvePause(centerA, cu, 0);
        accepting.get(20, TimeUnit.SECONDS);
        assertEquals("CANCELED", bookingStatus(booking));
    }

    private String bookingStatus(long id) {
        return jdbc.sql("select status from pt_bookings where id = :id").param("id", id).query(String.class).single();
    }

    private long membershipRow(long center, long cu, LocalDate end) {
        return insert("insert into memberships (center_id, center_user_id, name, months, price, started_on, ended_on, pause_rule, created_at, updated_at) values (" + center + ", " + cu + ", '일반', 1, 0, '" + today.minusDays(5) + "', '" + end + "', '" + ALLOWED + "', '" + now + "', '" + now + "')");
    }

    private long waitingRequest(long cu, int days) {
        return waitingRequest(centerA, cu, days);
    }

    private long waitingRequest(long center, long cu, int days) {
        return insert("insert into pt_bookings (center_id, center_user_id, trainer_id, product_name, lesson_minutes, scheduled_started_at, scheduled_ended_at, status, created_at, updated_at) values (" + center + ", " + cu + ", " + trainer + ", 'PT 1회권', 60, '" + today.plusDays(days) + " 10:00:00', '" + today.plusDays(days) + " 11:00:00', 'PENDING', '" + now + "', '" + now + "')");
    }

    // ---- 상품 ----

    @Test
    void productPartnerIsSameOwnersOtherCenter() throws Exception {
        String base = "\"name\":\"통합\",\"months\":1,\"price\":50000";
        Map<String, Object> p = data(call(asOwner(post("/api/owner/membership-products"), centerA, "{" + base + ",\"partner_center_id\":" + centerB + "}"), 200));
        assertEquals(centerB, num(p.get("partner_center_id")));
        long id = num(p.get("id"));
        // 자기 지점, 남의 대표 지점, 없는 지점은 이용 지점이 될 수 없다
        for (long bad : new long[] {centerA, centerX, 999999999L}) {
            call(asOwner(post("/api/owner/membership-products"), centerA, "{" + base + ",\"partner_center_id\":" + bad + "}"), 403);
        }
        call(asOwner(post("/api/owner/membership-products"), centerA, "{" + base + ",\"partner_center_id\":\"abc\"}"), 422);
        // 이용 지점이 없는 상품
        assertNull(data(call(asOwner(post("/api/owner/membership-products"), centerA, "{" + base + "}"), 200)).get("partner_center_id"));
        // 수정은 키를 보냈을 때만 바꾼다
        assertEquals(centerB, num(data(call(asOwner(patch("/api/owner/membership-products/" + id), centerA, "{\"name\":\"통합2\",\"months\":1,\"price\":50000}"), 200)).get("partner_center_id")));
        call(asOwner(patch("/api/owner/membership-products/" + id), centerA, "{" + base + ",\"partner_center_id\":" + centerX + "}"), 403);
        assertEquals(centerB, jdbc.sql("select partner_center_id from membership_products where id = :id").param("id", id).query(Long.class).single());
        assertNull(data(call(asOwner(patch("/api/owner/membership-products/" + id), centerA, "{" + base + ",\"partner_center_id\":null}"), 200)).get("partner_center_id"));
        // 목록에도 실린다
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> list = (List<Map<String, Object>>) call(asOwner(get("/api/owner/membership-products"), centerA, null), 200).get("data");
        assertEquals(centerB, num(list.stream().filter(m -> num(m.get("id")) == productBundle).findFirst().orElseThrow().get("partner_center_id")));
    }

    // ---- 판매 ----

    @Test
    void bundleContractNamesTheSharedBranch() throws Exception {
        jdbc.sql("update centers set name = :n where id = :id").param("n", TAG + "-B").param("id", centerB).update();
        for (long product : new long[] {productBundle, productPlain}) {
            insert("insert into product_contracts (center_id, product_type, product_id, pages, is_used, is_required, owner_id, created_at, updated_at) values (" + centerA + ", 'MEMBERSHIP', " + product + ", '[]', 1, 1, " + owner + ", '" + now + "', '" + now + "')");
        }
        long cuA = sell("01077772222");
        long plain = num(data(call(asOwner(post("/api/owner/center-users"), centerA, saleBody("김일반", "01077773333", productPlain, false)), 200)).get("id"));
        String sql = "select json_unquote(json_extract(summary, '$.product.shared_center')) as shared from member_contracts where center_user_id = :c";
        assertEquals(TAG + "-B", jdbc.sql(sql).param("c", cuA).query().singleRow().get("shared"));
        assertNull(jdbc.sql(sql).param("c", plain).query().singleRow().get("shared"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void bundleSaleMakesTwoMembershipsAndOnePayment() throws Exception {
        // 동의를 확인하지 않으면 아무것도 만들지 않는다
        Map<String, Object> refused = call(asOwner(post("/api/owner/center-users"), centerA, saleBody("홍길동", "01077771111", productBundle, false)), 403);
        assertTrue(String.valueOf(refused.get("message")).contains("두 지점 정보 제공 동의"), String.valueOf(refused));
        assertEquals(0L, jdbc.sql("select count(*) from center_users where contact = '01077771111'").query(Long.class).single());

        Map<String, Object> board = data(call(asOwner(post("/api/owner/center-users"), centerA, saleBody("홍길동", "01077771111", productBundle, true)), 200));
        long cuA = num(board.get("id"));
        long cuB = partnerRow("01077771111");
        Map<String, Object> partnerCu = jdbc.sql("select * from center_users where id = :id").param("id", cuB).query().singleRow();
        assertEquals("홍길동", partnerCu.get("name"));
        assertNull(partnerCu.get("user_id"));
        assertNull(partnerCu.get("email"));

        List<Map<String, Object>> sale = memberships(cuA);
        List<Map<String, Object>> usage = memberships(cuB);
        assertEquals(1, sale.size());
        assertEquals(1, usage.size());
        long saleId = num(sale.get(0).get("id"));
        assertEquals(saleId, num(sale.get(0).get("bundle_id")), "판매 행의 묶음 id 는 자기 id");
        assertEquals(100000L, num(sale.get(0).get("price")));
        assertEquals(centerB, num(usage.get(0).get("center_id")));
        assertEquals(saleId, num(usage.get(0).get("bundle_id")));
        assertEquals(0L, num(usage.get(0).get("price")), "이용 지점 행은 가격 0");
        assertNotNull(usage.get(0).get("partner_consented_at"));
        assertEquals(sale.get(0).get("started_on"), usage.get(0).get("started_on"));
        assertEquals(sale.get(0).get("ended_on"), usage.get(0).get("ended_on"));
        assertEquals(sale.get(0).get("pause_rule").toString(), usage.get(0).get("pause_rule").toString());
        // 결제는 판매 지점 행에만 남는다
        List<Map<String, Object>> payments = jdbc.sql("select * from payments where center_user_id in (:a, :b)").param("a", cuA).param("b", cuB).query().listOfRows();
        assertEquals(1, payments.size());
        assertEquals(centerA, num(payments.get(0).get("center_id")));
        assertEquals(saleId, num(payments.get(0).get("membership_id")));
        // 회원권 응답에 묶음 id 가 있다
        assertEquals(saleId, num(((Map<String, Object>) board.get("membership")).get("bundle_id")));
    }

    @Test
    void bundleSaleFindsExistingPartnerRowAndStartsAfterItsMembership() throws Exception {
        long cuB = insert("insert into center_users (center_id, name, contact, joined_on, created_at, updated_at) values (" + centerB + ", '기존', '01077772222', '" + today + "', '" + now + "', '" + now + "')");
        insert("insert into memberships (center_id, center_user_id, name, months, price, started_on, ended_on, created_at, updated_at) values (" + centerB + ", " + cuB + ", '먼저 산 것', 1, 10000, '" + today.minusDays(5) + "', '" + today.plusDays(9) + "', '" + now + "', '" + now + "')");
        long cuA = sell("01077772222");
        assertEquals(1L, jdbc.sql("select count(*) from center_users where center_id = :c and contact = '01077772222' and deleted_at is null").param("c", centerB).query(Long.class).single(), "같은 번호의 행을 쓴다");
        assertEquals(cuB, partnerRow("01077772222"));
        // 이용 지점에서 이미 쓰는 회원권이 끝난 다음 날부터 두 회원권이 같이 시작한다
        assertEquals(java.sql.Date.valueOf(today.plusDays(10)), memberships(cuA).get(0).get("started_on"));
        assertEquals(java.sql.Date.valueOf(today.plusDays(10)), memberships(cuB).get(1).get("started_on"));
        // 지운 행은 되살리지 않고 새로 만든다
        long gone = insert("insert into center_users (center_id, name, contact, joined_on, deleted_at, created_at, updated_at) values (" + centerB + ", '지운', '01077773333', '" + today + "', '" + now + "', '" + now + "', '" + now + "')");
        sell("01077773333");
        assertNotNull(jdbc.sql("select deleted_at from center_users where id = :id").param("id", gone).query().singleRow().get("deleted_at"));
        assertTrue(partnerRow("01077773333") != gone);
    }

    @Test
    void linkedMemberIsFoundByUserIdWhenSoldToExistingMember() throws Exception {
        long user = insert("insert into users (name, contact, created_at, updated_at) values ('" + TAG + "', '01077774444', '" + now + "', '" + now + "')");
        long cuA = insert("insert into center_users (center_id, user_id, name, contact, joined_on, linked_at, created_at, updated_at) values (" + centerA + ", " + user + ", '연동', '01077774444', '" + today + "', '" + now + "', '" + now + "', '" + now + "')");
        // 이용 지점에는 번호가 다른 행이 같은 사용자로 연동돼 있다
        long cuB = insert("insert into center_users (center_id, user_id, name, contact, joined_on, linked_at, created_at, updated_at) values (" + centerB + ", " + user + ", '연동', '01099990000', '" + today + "', '" + now + "', '" + now + "', '" + now + "')");
        call(asOwner(patch("/api/owner/center-users/" + cuA), centerA, saleBody("연동", "01077774444", productBundle, true)), 200);
        assertEquals(1, memberships(cuB).size(), "user_id 로 찾은 행에 이용 회원권이 생긴다");
        assertEquals(1L, jdbc.sql("select count(*) from center_users where center_id = :c and deleted_at is null").param("c", centerB).query(Long.class).single());
        assertEquals(1, memberships(cuA).size());
    }

    @Test
    void saleToOtherOwnersCenterOrWithoutPartnerStaysPlain() throws Exception {
        // 상품에 이용 지점이 있어도, 지점이 더는 같은 대표 것이 아니면 팔 수 없다
        jdbc.sql("update membership_products set partner_center_id = :x where id = :id").param("x", centerX).param("id", productBundle).update();
        call(asOwner(post("/api/owner/center-users"), centerA, saleBody("홍길동", "01077775555", productBundle, true)), 403);
        assertEquals(0L, jdbc.sql("select count(*) from center_users where contact = '01077775555'").query(Long.class).single());
        // 이용 지점이 없는 상품은 동의 없이 예전처럼 하나만 만든다
        long cuA = num(data(call(asOwner(post("/api/owner/center-users"), centerA, saleBody("홍길동", "01077776666", productPlain, false)), 200)).get("id"));
        assertNull(memberships(cuA).get(0).get("bundle_id"));
        assertEquals(0L, jdbc.sql("select count(*) from center_users where center_id = :c").param("c", centerB).query(Long.class).single());
    }

    // ---- 같이 움직이기 ----

    @Test
    void refundAdminEditAndDeleteMoveBothRows() throws Exception {
        long cuA = sell("01077781111");
        long cuB = partnerRow("01077781111");
        long saleId = num(memberships(cuA).get(0).get("id"));
        long usageId = num(memberships(cuB).get(0).get("id"));
        // 관리자가 이용 지점 행의 기간을 바꾸면 판매 행도 같이 바뀐다
        call(asAdmin(patch("/api/admin/memberships/" + usageId), "{\"started_on\":\"" + today.plusDays(2) + "\",\"ended_on\":\"" + today.plusDays(40) + "\"}"), 200);
        for (long id : new long[] {saleId, usageId}) {
            Map<String, Object> row = jdbc.sql("select started_on, ended_on from memberships where id = :id").param("id", id).query().singleRow();
            assertEquals(java.sql.Date.valueOf(today.plusDays(2)), row.get("started_on"));
            assertEquals(java.sql.Date.valueOf(today.plusDays(40)), row.get("ended_on"));
        }
        // 환불하면 이용 지점 회원권도 환불된다
        long paymentId = jdbc.sql("select id from payments where membership_id = :m").param("m", saleId).query(Long.class).single();
        call(asOwner(patch("/api/owner/payments/" + paymentId + "/refund"), centerA, "{\"refund_amount\":100000}"), 200);
        for (long id : new long[] {saleId, usageId}) {
            assertNotNull(jdbc.sql("select refunded_at from memberships where id = :id").param("id", id).query().singleRow().get("refunded_at"), "행 " + id);
        }
        // 매출과 환불은 판매 지점에만 잡히고 이용 지점은 둘 다 0 이다
        Map<String, Object> sold = data(call(asOwner(get("/api/owner/payments/summary"), centerA, null), 200));
        assertEquals(100000L, num(sold.get("sales_amount")));
        assertEquals(100000L, num(sold.get("refund_amount")));
        Map<String, Object> used = data(call(asOwner(get("/api/owner/payments/summary"), centerB, null), 200));
        assertEquals(0L, num(used.get("sales_amount")));
        assertEquals(0L, num(used.get("refund_amount")));
        // 지우면 같이 지워진다 (판매 행만 골라도)
        call(asAdmin(delete("/api/admin/memberships"), "{\"ids\":[" + saleId + "]}"), 200);
        for (long id : new long[] {saleId, usageId}) {
            assertNotNull(jdbc.sql("select deleted_at from memberships where id = :id").param("id", id).query().singleRow().get("deleted_at"), "행 " + id);
        }
    }

    @Test
    void pauseOnlyAtSaleCenterAndMovesBothRowsAndBack() throws Exception {
        long cuA = sell("01077782222");
        long cuB = partnerRow("01077782222");
        java.sql.Date from = (java.sql.Date) memberships(cuA).get(0).get("ended_on");
        // 이용 지점에서는 휴회할 수 없다
        Map<String, Object> refused = call(asOwner(post("/api/owner/membership-pauses"), centerB, "{\"center_user_id\":" + cuB + ",\"started_on\":\"" + today + "\",\"ended_on\":\"" + today.plusDays(6) + "\"}"), 403);
        assertEquals("통합 회원권은 구매한 지점에서 휴회해 주세요.", refused.get("message"));
        // 판매 지점에서 휴회하면 두 회원권의 종료일이 같이 늘어난다
        long pause = num(data(call(asOwner(post("/api/owner/membership-pauses"), centerA, "{\"center_user_id\":" + cuA + ",\"started_on\":\"" + today + "\",\"ended_on\":\"" + today.plusDays(6) + "\"}"), 200)).get("id"));
        java.sql.Date extended = java.sql.Date.valueOf(from.toLocalDate().plusDays(7));
        assertEquals(extended, memberships(cuA).get(0).get("ended_on"));
        assertEquals(extended, memberships(cuB).get(0).get("ended_on"));
        // 해제하면 둘 다 돌아온다
        assertNull(tx.execute(st -> pauses.release(pauses.find(pause))));
        assertEquals(from, memberships(cuA).get(0).get("ended_on"));
        assertEquals(from, memberships(cuB).get(0).get("ended_on"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void partnerCheckInIsBlockedWhileTheSaleCenterPauseCoversTheBundle() throws Exception {
        long user = insert("insert into users (name, contact, created_at, updated_at) values ('" + TAG + "', '01077783333', '" + now + "', '" + now + "')");
        long cuA = insert("insert into center_users (center_id, user_id, name, contact, joined_on, linked_at, created_at, updated_at) values (" + centerA + ", " + user + ", '연동', '01077783333', '" + today + "', '" + now + "', '" + now + "', '" + now + "')");
        call(asOwner(patch("/api/owner/center-users/" + cuA), centerA, saleBody("연동", "01077783333", productBundle, true)), 200);
        long cuB = partnerRow("01077783333");
        call(asOwner(post("/api/owner/membership-pauses"), centerA, "{\"center_user_id\":" + cuA + ",\"started_on\":\"" + today + "\",\"ended_on\":\"" + today.plusDays(3) + "\"}"), 200);
        String code = jdbc.sql("select check_in_code from centers where id = :id").param("id", centerB).query(String.class).single();
        var req = post("/api/check-ins").header("Authorization", "Bearer " + jwt.issue(AccountType.USER, user, "http://x/")).header("X-Real-IP", "10.9.9." + IP.getAndIncrement())
                .header("X-Center-Id", String.valueOf(centerB)).contentType("application/json").content("{\"check_in_code\":\"" + code + "\"}");
        Map<String, Object> refused = call(req, 403);
        assertTrue(String.valueOf(refused.get("message")).startsWith("휴회 중에는 체크인할 수 없어요"), String.valueOf(refused));
        assertEquals(0L, jdbc.sql("select count(*) from check_ins where center_user_id = :c").param("c", cuB).query(Long.class).single());
    }

    // ---- 지점을 넘긴 통합 회원권: 휴회는 지점마다 따로 ----

    private void handOver(long center) {
        jdbc.sql("update centers set owner_id = " + other + " where id = " + center).update();
    }

    private LocalDate endOf(long cu) {
        return ((java.sql.Date) memberships(cu).get(0).get("ended_on")).toLocalDate();
    }

    private long pauseWeek(long cu, int from) throws Exception {
        return num(data(call(asOwner(post("/api/owner/membership-pauses"), centerA, "{\"center_user_id\":" + cu + ",\"started_on\":\"" + today.plusDays(from) + "\",\"ended_on\":\"" + today.plusDays(from + 6) + "\"}"), 200)).get("id"));
    }

    @Test
    void afterHandOverPauseAndReleaseStayAtTheOwnersBranch() throws Exception {
        long cuA = sell("01077786661");
        long cuB = partnerRow("01077786661");
        LocalDate from = endOf(cuA);
        long ticket = insert("insert into pt_tickets (center_id, center_user_id, trainer_id, name, type, lesson_count, lesson_minutes, price, started_on, expired_on, created_at, updated_at) values (" + centerB + ", " + cuB + ", " + trainer + ", 'PT', 'PAID', 10, 60, 0, '" + today + "', '" + today.plusDays(20) + "', '" + now + "', '" + now + "')");
        long request = waitingRequest(centerB, cuB, 2);
        handOver(centerB);

        long pause = pauseWeek(cuA, 0);
        assertEquals(from.plusDays(7), endOf(cuA));
        assertEquals(from, endOf(cuB));
        assertEquals(java.sql.Date.valueOf(today.plusDays(20)), jdbc.sql("select expired_on from pt_tickets where id = " + ticket).query().singleRow().get("expired_on"));
        assertEquals("PENDING", bookingStatus(request));
        assertTrue(!pauses.bundleStopped(cuB, today));

        assertNull(tx.execute(st -> pauses.release(pauses.find(pause))));
        assertEquals(from, endOf(cuA));
        assertEquals(from, endOf(cuB));
    }

    @Test
    void afterHandOverRetroPauseDoesNotSeeTheOtherBranchesLessons() throws Exception {
        long cuA = sell("01077786664");
        long cuB = partnerRow("01077786664");
        jdbc.sql("update memberships set started_on = '" + today.minusDays(10) + "' where center_user_id in (" + cuA + ", " + cuB + ")").update();
        long ticket = insert("insert into pt_tickets (center_id, center_user_id, trainer_id, name, type, lesson_count, lesson_minutes, price, started_on, expired_on, created_at, updated_at) values (" + centerB + ", " + cuB + ", " + trainer + ", 'PT', 'PAID', 10, 60, 0, '" + today.minusDays(10) + "', '" + today.plusDays(20) + "', '" + now + "', '" + now + "')");
        insert("insert into lessons (center_id, center_user_id, trainer_id, pt_ticket_id, round, status, scheduled_started_at, scheduled_ended_at, created_at, updated_at) values (" + centerB + ", " + cuB + ", " + trainer + ", " + ticket + ", 1, 'COMPLETED', '" + today.minusDays(2) + " 10:00:00', '" + today.minusDays(2) + " 11:00:00', '" + now + "', '" + now + "')");
        String range = "\"started_on\":\"" + today.minusDays(3) + "\",\"ended_on\":\"" + today.plusDays(3) + "\"";
        String preview = "/api/owner/membership-pauses/preview?center_user_id=" + cuA + "&started_on=" + today.minusDays(3) + "&ended_on=" + today.plusDays(3);
        assertEquals(1, ((List<?>) data(call(asOwner(get(preview), centerA, null), 200)).get("used_records")).size());

        handOver(centerB);
        assertEquals(0, ((List<?>) data(call(asOwner(get(preview), centerA, null), 200)).get("used_records")).size());
        call(asOwner(post("/api/owner/membership-pauses"), centerA, "{\"center_user_id\":" + cuA + "," + range + ",\"retro_reason\":\"입원\"}"), 200);
    }

    @Test
    void pauseFromBeforeHandOverReleasesBothAndLaterOwnPauseDoesNotLeak() throws Exception {
        long cuA = sell("01077786662");
        long cuB = partnerRow("01077786662");
        LocalDate from = endOf(cuA);
        long before = pauseWeek(cuA, 0);
        handOver(centerB);
        pauseWeek(cuA, 7);
        assertEquals(from.plusDays(14), endOf(cuA));
        assertEquals(from.plusDays(7), endOf(cuB));
        assertNull(tx.execute(st -> pauses.release(pauses.find(before))));
        assertEquals(from.plusDays(7), endOf(cuA));
        assertEquals(from, endOf(cuB));
    }

    @Test
    void afterHandOverTheNextBundleRowAtMyBranchIsPushedWithoutMovingTheOtherOwnersRow() throws Exception {
        long cuA = sell("01077786663");
        long cuB = partnerRow("01077786663");
        LocalDate end = endOf(cuA);
        // 지점 B 가 판 통합권의 이용 행이 A 에서 다음 차례다
        String dates = "'" + end.plusDays(1) + "', '" + end.plusDays(30) + "', '" + now + "', '" + now + "'";
        long sale = insert("insert into memberships (center_id, center_user_id, name, months, price, started_on, ended_on, created_at, updated_at) values (" + centerB + ", " + cuB + ", '다음', 1, 0, " + dates + ")");
        long usage = insert("insert into memberships (center_id, center_user_id, name, months, price, started_on, ended_on, created_at, updated_at) values (" + centerA + ", " + cuA + ", '다음', 1, 0, " + dates + ")");
        jdbc.sql("update memberships set bundle_id = " + sale + " where id in (" + sale + ", " + usage + ")").update();
        handOver(centerB);

        pauseWeek(cuA, 0);
        String startedOn = "select started_on from memberships where id = ";
        assertEquals(java.sql.Date.valueOf(end.plusDays(8)), jdbc.sql(startedOn + usage).query().singleRow().get("started_on"));
        assertEquals(java.sql.Date.valueOf(end.plusDays(1)), jdbc.sql(startedOn + sale).query().singleRow().get("started_on"));
        assertEquals(end, endOf(cuB));
    }

    // ---- 지점 규정: 여러 이용권 휴회 ----

    private long cuWithTwoMemberships() {
        long cu = insert("insert into center_users (center_id, name, contact, joined_on, created_at, updated_at) values (" + centerA + ", '여럿', '01077784444', '" + today + "', '" + now + "', '" + now + "')");
        insert("insert into memberships (center_id, center_user_id, name, months, price, started_on, ended_on, pause_rule, created_at, updated_at) values (" + centerA + ", " + cu + ", '지금 것', 1, 0, '" + today.minusDays(5) + "', '" + today.plusDays(5) + "', '" + ALLOWED + "', '" + now + "', '" + now + "')");
        insert("insert into memberships (center_id, center_user_id, name, months, price, started_on, ended_on, pause_rule, created_at, updated_at) values (" + centerA + ", " + cu + ", '다음 것', 1, 0, '" + today.plusDays(6) + "', '" + today.plusDays(35) + "', '" + ALLOWED + "', '" + now + "', '" + now + "')");
        return cu;
    }

    private String pauseBody(long cu, int days) {
        return "{\"center_user_id\":" + cu + ",\"started_on\":\"" + today + "\",\"ended_on\":\"" + today.plusDays(days - 1) + "\"}";
    }

    @Test
    void blockRuleKeepsRefusingSeveralOfTheSameKind() throws Exception {
        long cu = cuWithTwoMemberships();
        Map<String, Object> refused = call(asOwner(post("/api/owner/membership-pauses"), centerA, pauseBody(cu, 3)), 403);
        assertEquals("같은 종류의 이용권이 여러 장이면 아직 휴회할 수 없어요.", refused.get("message"));
    }

    @Test
    void extendRuleStretchesTheCurrentMembershipAndPushesTheNextOneBack() throws Exception {
        call(asOwner(patch("/api/owner/center/branch-rules"), centerA, "{\"multi_pause_rule\":\"EXTEND\"}"), 200);
        long cu = cuWithTwoMemberships();
        long first = num(memberships(cu).get(0).get("id"));
        long second = num(memberships(cu).get(1).get("id"));
        long ticketA = insert("insert into pt_tickets (center_id, center_user_id, trainer_id, name, type, lesson_count, lesson_minutes, price, started_on, expired_on, pause_rule, created_at, updated_at) values (" + centerA + ", " + cu + ", " + trainer + ", 'PT 가', 'PAID', 10, 60, 0, '" + today.minusDays(3) + "', '" + today.plusDays(20) + "', '" + ALLOWED + "', '" + now + "', '" + now + "')");
        long ticketB = insert("insert into pt_tickets (center_id, center_user_id, trainer_id, name, type, lesson_count, lesson_minutes, price, started_on, expired_on, pause_rule, created_at, updated_at) values (" + centerA + ", " + cu + ", " + trainer + ", 'PT 나', 'PAID', 10, 60, 0, '" + today.minusDays(2) + "', '" + today.plusDays(40) + "', '" + ALLOWED + "', '" + now + "', '" + now + "')");
        long pause = num(data(call(asOwner(post("/api/owner/membership-pauses"), centerA, pauseBody(cu, 3)), 200)).get("id"));
        // 지금 이용 중인 회원권은 종료일만 늘고, 아직 시작 전인 회원권은 시작도 끝도 휴회 일수만큼 뒤로 밀린다
        assertEquals(java.sql.Date.valueOf(today.plusDays(8)), memberships(cu).get(0).get("ended_on"));
        assertEquals(java.sql.Date.valueOf(today.minusDays(5)), memberships(cu).get(0).get("started_on"));
        assertEquals(java.sql.Date.valueOf(today.plusDays(9)), memberships(cu).get(1).get("started_on"));
        assertEquals(java.sql.Date.valueOf(today.plusDays(38)), memberships(cu).get(1).get("ended_on"));
        // PT 이용권이 여러 장이면 각 만료일을 늘린다
        assertEquals(java.sql.Date.valueOf(today.plusDays(23)), jdbc.sql("select expired_on from pt_tickets where id = :id").param("id", ticketA).query().singleRow().get("expired_on"));
        assertEquals(java.sql.Date.valueOf(today.plusDays(43)), jdbc.sql("select expired_on from pt_tickets where id = :id").param("id", ticketB).query().singleRow().get("expired_on"));
        // 조기 해제하면 모두 되돌아온다
        assertNull(tx.execute(st -> pauses.release(pauses.find(pause))));
        assertEquals(java.sql.Date.valueOf(today.plusDays(5)), jdbc.sql("select ended_on from memberships where id = :id").param("id", first).query().singleRow().get("ended_on"));
        assertEquals(java.sql.Date.valueOf(today.plusDays(6)), jdbc.sql("select started_on from memberships where id = :id").param("id", second).query().singleRow().get("started_on"));
        assertEquals(java.sql.Date.valueOf(today.plusDays(35)), jdbc.sql("select ended_on from memberships where id = :id").param("id", second).query().singleRow().get("ended_on"));
        assertEquals(java.sql.Date.valueOf(today.plusDays(20)), jdbc.sql("select expired_on from pt_tickets where id = :id").param("id", ticketA).query().singleRow().get("expired_on"));
    }

    @Test
    void extendRuleStillRefusesWhenNothingIsInUse() throws Exception {
        call(asOwner(patch("/api/owner/center/branch-rules"), centerA, "{\"multi_pause_rule\":\"EXTEND\"}"), 200);
        long cu = insert("insert into center_users (center_id, name, contact, joined_on, created_at, updated_at) values (" + centerA + ", '대기', '01077785555', '" + today + "', '" + now + "', '" + now + "')");
        insert("insert into memberships (center_id, center_user_id, name, months, price, started_on, ended_on, pause_rule, created_at, updated_at) values (" + centerA + ", " + cu + ", '다음 것', 1, 0, '" + today.plusDays(6) + "', '" + today.plusDays(35) + "', '" + ALLOWED + "', '" + now + "', '" + now + "')");
        Map<String, Object> refused = call(asOwner(post("/api/owner/membership-pauses"), centerA, pauseBody(cu, 3)), 403);
        assertTrue(String.valueOf(refused.get("message")).contains("이용 시작 전 날짜는 휴회할 수 없어요"), String.valueOf(refused));
    }

    @Test
    void shiftedMembershipIsNotCountedAsPaused() throws Exception {
        call(asOwner(patch("/api/owner/center/branch-rules"), centerA, "{\"multi_pause_rule\":\"EXTEND\"}"), 200);
        long cu = cuWithTwoMemberships();
        long second = num(memberships(cu).get(1).get("id"));
        jdbc.sql("update memberships set pause_rule = '{\"is_allowed\":1,\"count\":1}' where id = :id").param("id", second).update();
        // 첫 휴회는 다음 회원권의 날짜만 뒤로 밀었다. 그 회원권이 시작된 뒤의 첫 휴회는 횟수 1회 안이어야 한다
        call(asOwner(post("/api/owner/membership-pauses"), centerA, pauseBody(cu, 3)), 200);
        call(asOwner(post("/api/owner/membership-pauses"), centerA, "{\"center_user_id\":" + cu + ",\"started_on\":\"" + today.plusDays(20) + "\",\"ended_on\":\"" + today.plusDays(22) + "\"}"), 200);
    }

    @Test
    void shiftedBundleDoesNotBlockTheOtherCentersCheckIn() throws Exception {
        call(asOwner(patch("/api/owner/center/branch-rules"), centerA, "{\"multi_pause_rule\":\"EXTEND\"}"), 200);
        long user = insert("insert into users (name, contact, created_at, updated_at) values ('" + TAG + "', '01077790000', '" + now + "', '" + now + "')");
        long cuA = insert("insert into center_users (center_id, user_id, name, contact, joined_on, linked_at, created_at, updated_at) values (" + centerA + ", " + user + ", '연동', '01077790001', '" + today + "', '" + now + "', '" + now + "', '" + now + "')");
        long cuB = insert("insert into center_users (center_id, user_id, name, contact, joined_on, linked_at, created_at, updated_at) values (" + centerB + ", " + user + ", '연동', '01077790002', '" + today + "', '" + now + "', '" + now + "', '" + now + "')");
        insert("insert into memberships (center_id, center_user_id, name, months, price, started_on, ended_on, pause_rule, created_at, updated_at) values (" + centerA + ", " + cuA + ", '지금 것', 1, 0, '" + today.minusDays(5) + "', '" + today.plusDays(5) + "', '" + ALLOWED + "', '" + now + "', '" + now + "')");
        insert("insert into memberships (center_id, center_user_id, name, months, price, started_on, ended_on, pause_rule, created_at, updated_at) values (" + centerB + ", " + cuB + ", '제휴 지점 것', 1, 0, '" + today.minusDays(5) + "', '" + today.plusDays(20) + "', '" + ALLOWED + "', '" + now + "', '" + now + "')");
        // 통합 회원권은 두 지점의 다음 시작일 중 늦은 날(오늘+21)부터 시작한다 = 아직 시작 전
        call(asOwner(patch("/api/owner/center-users/" + cuA), centerA, saleBody("연동", "01077790001", productBundle, true)), 200);
        call(asOwner(post("/api/owner/membership-pauses"), centerA, pauseBody(cuA, 3)), 200);
        assertEquals(java.sql.Date.valueOf(today.plusDays(24)), jdbc.sql("select started_on from memberships where center_user_id = :c and bundle_id is not null and center_id = :a").param("c", cuA).param("a", centerA).query().singleRow().get("started_on"), "통합권은 날짜만 밀렸다");
        String code = jdbc.sql("select check_in_code from centers where id = :id").param("id", centerB).query(String.class).single();
        call(post("/api/check-ins").header("Authorization", "Bearer " + jwt.issue(AccountType.USER, user, "http://x/")).header("X-Real-IP", "10.9.9." + IP.getAndIncrement())
                .header("X-Center-Id", String.valueOf(centerB)).contentType("application/json").content("{\"check_in_code\":\"" + code + "\"}"), 200);
    }

    // ---- 통합 회원권 휴회: 이용 지점의 다음 회원권 밀기, PT 만 멈춘 이용 지점 체크인 ----

    long partnerMembership(long cuB, String name, LocalDate from, LocalDate to) {
        return insert("insert into memberships (center_id, center_user_id, name, months, price, started_on, ended_on, pause_rule, created_at, updated_at) values (" + centerB + ", " + cuB + ", '" + name + "', 1, 0, '" + from + "', '" + to + "', '" + ALLOWED + "', '" + now + "', '" + now + "')");
    }

    LocalDate dateOf(long membershipId, String column) {
        return ((java.sql.Date) jdbc.sql("select " + column + " d from memberships where id = :id").param("id", membershipId).query().singleRow().get("d")).toLocalDate();
    }

    @Test
    @SuppressWarnings("unchecked")
    void saleCenterPausePushesPartnersNextMembershipsByTheOverlapAndGivesThemBack() throws Exception {
        long cuA = sell("01077791111");
        long cuB = partnerRow("01077791111");
        LocalDate end = ((java.sql.Date) memberships(cuA).get(0).get("ended_on")).toLocalDate();
        long past = partnerMembership(cuB, "지난 것", today.minusDays(40), today.minusDays(10));
        long first = partnerMembership(cuB, "다음 것", end.plusDays(1), end.plusDays(30));
        long second = partnerMembership(cuB, "그 다음 것", end.plusDays(33), end.plusDays(60));
        long third = partnerMembership(cuB, "멀리 있는 것", end.plusDays(80), end.plusDays(110));
        Map<String, Object> made = data(call(asOwner(post("/api/owner/membership-pauses"), centerA, pauseBody(cuA, 7)), 200));
        long pause = num(made.get("id"));
        // 통합 회원권은 7일 늘고, 맞닿아 있던 다음 회원권은 7일, 이틀 떨어져 있던 그 다음 회원권은 겹친 5일만 밀린다. 멀리 있는 것과 지난 것은 그대로
        assertEquals(end.plusDays(7), dateOf(num(memberships(cuB).get(0).get("id")), "ended_on"));
        assertEquals(end.plusDays(8), dateOf(first, "started_on"));
        assertEquals(end.plusDays(37), dateOf(first, "ended_on"));
        assertEquals(end.plusDays(38), dateOf(second, "started_on"));
        assertEquals(end.plusDays(65), dateOf(second, "ended_on"));
        assertEquals(end.plusDays(80), dateOf(third, "started_on"));
        assertEquals(today.minusDays(40), dateOf(past, "started_on"));
        assertEquals(today.minusDays(10), dateOf(past, "ended_on"));
        // 휴회 내역에 밀린 회원권이 남는다
        List<Map<String, Object>> tickets = (List<Map<String, Object>>) made.get("tickets");
        assertEquals(List.of(7L, 5L), tickets.stream().filter(t -> t.get("pushed_days") != null).map(t -> num(t.get("pushed_days"))).toList());
        // 해제하면 밀린 것도 돌아온다
        assertNull(tx.execute(st -> pauses.release(pauses.find(pause))));
        assertEquals(end.plusDays(1), dateOf(first, "started_on"));
        assertEquals(end.plusDays(30), dateOf(first, "ended_on"));
        assertEquals(end.plusDays(33), dateOf(second, "started_on"));
        assertEquals(end.plusDays(60), dateOf(second, "ended_on"));
        assertEquals(end, dateOf(num(memberships(cuB).get(0).get("id")), "ended_on"));
    }

    @Test
    void earlyReleaseGivesBackOnlyWhatWasPushed() throws Exception {
        long cuA = sell("01077791112");
        long cuB = partnerRow("01077791112");
        jdbc.sql("update memberships set started_on = :d where center_user_id in (:cus) and bundle_id is not null").param("d", today.minusDays(10)).param("cus", List.of(cuA, cuB)).update();
        LocalDate end = ((java.sql.Date) memberships(cuA).get(0).get("ended_on")).toLocalDate();
        long first = partnerMembership(cuB, "다음 것", end.plusDays(1), end.plusDays(30));
        long second = partnerMembership(cuB, "그 다음 것", end.plusDays(33), end.plusDays(60));
        // 어제부터 7일 휴회(소급) 승인 -> 오늘 해제하면 6일을 돌려받아 실제로 쉰 날은 1일이다
        long pause = num(data(call(asOwner(post("/api/owner/membership-pauses"), centerA, "{\"center_user_id\":" + cuA + ",\"started_on\":\"" + today.minusDays(1) + "\",\"ended_on\":\"" + today.plusDays(5) + "\",\"retro_reason\":\"테스트\"}"), 200)).get("id"));
        assertEquals(end.plusDays(8), dateOf(first, "started_on"));
        assertEquals(end.plusDays(38), dateOf(second, "started_on"));
        assertNull(tx.execute(st -> pauses.release(pauses.find(pause))));
        // 1일 늘어난 통합 회원권은 맞닿은 다음 회원권을 1일 밀고, 이틀 떨어진 그 다음 회원권은 겹치지 않아 원래 날짜로 돌아온다
        assertEquals(end.plusDays(2), dateOf(first, "started_on"));
        assertEquals(end.plusDays(31), dateOf(first, "ended_on"));
        assertEquals(end.plusDays(33), dateOf(second, "started_on"));
        assertEquals(end.plusDays(60), dateOf(second, "ended_on"));
    }

    /** 판매 지점(A)과 이용 지점(B)에 같은 기간의 통합 회원권 한 쌍을 직접 만든다. {판매 행 id, 이용 행 id} */
    private long[] bundlePair(long cuA, long cuB, LocalDate from, LocalDate to) {
        long sale = insert("insert into memberships (center_id, center_user_id, name, months, price, started_on, ended_on, pause_rule, created_at, updated_at) values (" + centerA + ", " + cuA + ", '대기 통합권', 1, 100000, '" + from + "', '" + to + "', '" + ALLOWED + "', '" + now + "', '" + now + "')");
        jdbc.sql("update memberships set bundle_id = id where id = :id").param("id", sale).update();
        long usage = insert("insert into memberships (center_id, center_user_id, bundle_id, name, months, price, started_on, ended_on, pause_rule, created_at, updated_at) values (" + centerB + ", " + cuB + ", " + sale + ", '대기 통합권', 1, 0, '" + from + "', '" + to + "', '" + ALLOWED + "', '" + now + "', '" + now + "')");
        return new long[] {sale, usage};
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> pushedBy(Map<String, Object> made) {
        return ((List<Map<String, Object>>) made.get("tickets")).stream().filter(t -> t.get("pushed_days") != null).toList();
    }

    @Test
    void waitingBundleThatOnlyShiftsAlsoPushesThePartnersMembershipAfterIt() throws Exception {
        call(asOwner(patch("/api/owner/center/branch-rules"), centerA, "{\"multi_pause_rule\":\"EXTEND\"}"), 200);
        long cuA = sell("01077791121");
        long cuB = partnerRow("01077791121");
        LocalDate end = ((java.sql.Date) memberships(cuA).get(0).get("ended_on")).toLocalDate();
        // 지금 쓰는 통합권 뒤에 대기 중인 통합권이 이어지고, 이용 지점에는 그 대기 통합권 바로 뒤에 일반 회원권, 한참 뒤에 또 하나가 있다
        long[] waiting = bundlePair(cuA, cuB, end.plusDays(1), end.plusDays(30));
        long after = partnerMembership(cuB, "대기 통합권 뒤", end.plusDays(31), end.plusDays(60));
        long far = partnerMembership(cuB, "한참 뒤", end.plusDays(70), end.plusDays(100));
        Map<String, Object> preview = data(call(asOwner(get("/api/owner/membership-pauses/preview?center_user_id=" + cuA + "&started_on=" + today + "&ended_on=" + today.plusDays(6)), centerA, null), 200));
        assertEquals(List.of(7L), pushedBy(preview).stream().map(t -> num(t.get("pushed_days"))).toList(), "승인 전 미리보기에도 보여야 한다");
        long pause = num(data(call(asOwner(post("/api/owner/membership-pauses"), centerA, pauseBody(cuA, 7)), 200)).get("id"));
        // 대기 통합권은 양쪽 지점 행이 7일 밀리고, 이용 지점의 바로 뒤 회원권도 7일 밀려 겹치지 않는다. 한참 뒤의 것은 그대로
        assertEquals(end.plusDays(8), dateOf(waiting[0], "started_on"));
        assertEquals(end.plusDays(37), dateOf(waiting[0], "ended_on"));
        assertEquals(end.plusDays(8), dateOf(waiting[1], "started_on"));
        assertEquals(end.plusDays(37), dateOf(waiting[1], "ended_on"));
        assertEquals(end.plusDays(38), dateOf(after, "started_on"));
        assertEquals(end.plusDays(67), dateOf(after, "ended_on"));
        assertEquals(end.plusDays(70), dateOf(far, "started_on"));
        // 해제하면 모두 돌아온다
        assertNull(tx.execute(st -> pauses.release(pauses.find(pause))));
        assertEquals(end.plusDays(31), dateOf(after, "started_on"));
        assertEquals(end.plusDays(60), dateOf(after, "ended_on"));
        assertEquals(end.plusDays(1), dateOf(waiting[1], "started_on"));
        assertEquals(end.plusDays(30), dateOf(waiting[1], "ended_on"));
    }

    @Test
    void aMembershipPushedFromTwoStartingPointsIsRecordedOnceAndGivenBackOnce() throws Exception {
        call(asOwner(patch("/api/owner/center/branch-rules"), centerA, "{\"multi_pause_rule\":\"EXTEND\"}"), 200);
        long cuA = sell("01077791122");
        long cuB = partnerRow("01077791122");
        LocalDate end = ((java.sql.Date) memberships(cuA).get(0).get("ended_on")).toLocalDate();
        // 대기 통합권이 3일뿐이라, 지금 쓰는 통합권이 늘어난 날(4일)과 대기 통합권이 밀린 날(7일) 모두에 뒤 회원권이 걸린다
        long[] waiting = bundlePair(cuA, cuB, end.plusDays(1), end.plusDays(3));
        long after = partnerMembership(cuB, "대기 통합권 뒤", end.plusDays(4), end.plusDays(33));
        Map<String, Object> made = data(call(asOwner(post("/api/owner/membership-pauses"), centerA, pauseBody(cuA, 7)), 200));
        assertEquals(List.of(after), pushedBy(made).stream().map(t -> num(t.get("id"))).toList(), "같은 회원권은 한 항목만 남는다");
        assertEquals(7L, num(pushedBy(made).get(0).get("pushed_days")));
        assertEquals(end.plusDays(11), dateOf(after, "started_on"));
        assertEquals(end.plusDays(40), dateOf(after, "ended_on"));
        assertNull(tx.execute(st -> pauses.release(pauses.find(num(made.get("id"))))));
        assertEquals(end.plusDays(4), dateOf(after, "started_on"));
        assertEquals(end.plusDays(33), dateOf(after, "ended_on"));
        assertEquals(end.plusDays(1), dateOf(waiting[0], "started_on"));
    }

    @Test
    void overlappingWaitingMembershipsKeepPushingTheOnesBehindThem() throws Exception {
        long cuA = sell("01077791123");
        long cuB = partnerRow("01077791123");
        LocalDate end = ((java.sql.Date) memberships(cuA).get(0).get("ended_on")).toLocalDate();
        // 이용 지점에 기간이 겹친 회원권(안에 든 것)이 있어도, 가장 늦게 끝나는 회원권 뒤의 것은 밀려야 한다
        long outer = partnerMembership(cuB, "긴 것", end.plusDays(1), end.plusDays(30));
        long inner = partnerMembership(cuB, "안에 든 것", end.plusDays(5), end.plusDays(10));
        long behind = partnerMembership(cuB, "뒤", end.plusDays(31), end.plusDays(60));
        call(asOwner(post("/api/owner/membership-pauses"), centerA, pauseBody(cuA, 7)), 200);
        assertEquals(end.plusDays(8), dateOf(outer, "started_on"));
        assertEquals(end.plusDays(12), dateOf(inner, "started_on"));
        assertEquals(end.plusDays(38), dateOf(behind, "started_on"));
    }

    @Test
    void aPushedBundleSoldByThePartnerAlsoPushesItsOwnUsageCentersNextMembership() throws Exception {
        long cuA = sell("01077791124");
        long cuB = partnerRow("01077791124");
        long centerC = center(owner);
        long cuC = insert("insert into center_users (center_id, name, contact, joined_on, created_at, updated_at) values (" + centerC + ", '세 번째', '01077791124', '" + today + "', '" + now + "', '" + now + "')");
        LocalDate end = ((java.sql.Date) memberships(cuA).get(0).get("ended_on")).toLocalDate();
        // B 가 판 통합권(이용 지점 C)이 A 의 통합권 이용 행 바로 뒤에 있고, C 에는 그 이용 행 바로 뒤에 일반 회원권이 있다
        long sold = insert("insert into memberships (center_id, center_user_id, name, months, price, started_on, ended_on, pause_rule, created_at, updated_at) values (" + centerB + ", " + cuB + ", 'B 통합권', 1, 100000, '" + end.plusDays(1) + "', '" + end.plusDays(30) + "', '" + ALLOWED + "', '" + now + "', '" + now + "')");
        jdbc.sql("update memberships set bundle_id = id where id = :id").param("id", sold).update();
        long usage = insert("insert into memberships (center_id, center_user_id, bundle_id, name, months, price, started_on, ended_on, pause_rule, created_at, updated_at) values (" + centerC + ", " + cuC + ", " + sold + ", 'B 통합권', 1, 0, '" + end.plusDays(1) + "', '" + end.plusDays(30) + "', '" + ALLOWED + "', '" + now + "', '" + now + "')");
        long behindC = insert("insert into memberships (center_id, center_user_id, name, months, price, started_on, ended_on, pause_rule, created_at, updated_at) values (" + centerC + ", " + cuC + ", 'C 일반', 1, 0, '" + end.plusDays(31) + "', '" + end.plusDays(60) + "', '" + ALLOWED + "', '" + now + "', '" + now + "')");
        Map<String, Object> made = data(call(asOwner(post("/api/owner/membership-pauses"), centerA, pauseBody(cuA, 7)), 200));
        assertEquals(end.plusDays(8), dateOf(sold, "started_on"));
        assertEquals(end.plusDays(8), dateOf(usage, "started_on"));
        assertEquals(end.plusDays(38), dateOf(behindC, "started_on"));
        assertEquals(end.plusDays(67), dateOf(behindC, "ended_on"));
        assertNull(tx.execute(st -> pauses.release(pauses.find(num(made.get("id"))))));
        assertEquals(end.plusDays(1), dateOf(sold, "started_on"));
        assertEquals(end.plusDays(1), dateOf(usage, "started_on"));
        assertEquals(end.plusDays(31), dateOf(behindC, "started_on"));
        assertEquals(end.plusDays(60), dateOf(behindC, "ended_on"));
    }

    /** 다른 지점이 판 통합권: 판매 행은 그 지점, 이용 행은 A. {판매 행 id, 이용 행 id} */
    private long[] bundleSoldBy(long seller, long sellerCu, long cuA, LocalDate from, LocalDate to) {
        long sale = insert("insert into memberships (center_id, center_user_id, name, months, price, started_on, ended_on, pause_rule, created_at, updated_at) values (" + seller + ", " + sellerCu + ", '제휴 통합권', 1, 100000, '" + from + "', '" + to + "', '" + ALLOWED + "', '" + now + "', '" + now + "')");
        jdbc.sql("update memberships set bundle_id = id where id = :id").param("id", sale).update();
        long usage = insert("insert into memberships (center_id, center_user_id, bundle_id, name, months, price, started_on, ended_on, pause_rule, created_at, updated_at) values (" + centerA + ", " + cuA + ", " + sale + ", '제휴 통합권', 1, 0, '" + from + "', '" + to + "', '" + ALLOWED + "', '" + now + "', '" + now + "')");
        return new long[] {sale, usage};
    }

    @Test
    void pauseAlsoPushesTheBundleSoldByThePartnerThatFollowsAtThisCenter() throws Exception {
        call(asOwner(patch("/api/owner/center/branch-rules"), centerA, "{\"multi_pause_rule\":\"EXTEND\"}"), 200);
        long cuA = sell("01077791125");
        long cuB = partnerRow("01077791125");
        LocalDate end = ((java.sql.Date) memberships(cuA).get(0).get("ended_on")).toLocalDate();
        // A 통합권 → A 일반권 → B 통합권 → B 일반권
        long plain = insert("insert into memberships (center_id, center_user_id, name, months, price, started_on, ended_on, pause_rule, created_at, updated_at) values (" + centerA + ", " + cuA + ", 'A 일반', 1, 0, '" + end.plusDays(1) + "', '" + end.plusDays(30) + "', '" + ALLOWED + "', '" + now + "', '" + now + "')");
        long[] soldByB = bundleSoldBy(centerB, cuB, cuA, end.plusDays(31), end.plusDays(60));
        long after = partnerMembership(cuB, "B 일반", end.plusDays(61), end.plusDays(90));
        Map<String, Object> made = data(call(asOwner(post("/api/owner/membership-pauses"), centerA, pauseBody(cuA, 7)), 200));
        assertEquals(end.plusDays(8), dateOf(plain, "started_on"));
        assertEquals(end.plusDays(38), dateOf(soldByB[0], "started_on"));
        assertEquals(end.plusDays(38), dateOf(soldByB[1], "started_on"));
        assertEquals(end.plusDays(68), dateOf(after, "started_on"));
        assertNull(tx.execute(st -> pauses.release(pauses.find(num(made.get("id"))))));
        assertEquals(end.plusDays(1), dateOf(plain, "started_on"));
        assertEquals(end.plusDays(31), dateOf(soldByB[0], "started_on"));
        assertEquals(end.plusDays(31), dateOf(soldByB[1], "started_on"));
        assertEquals(end.plusDays(61), dateOf(after, "started_on"));
    }

    @Test
    void earlyReleaseReturnsEachCenterByItsOwnOverlap() throws Exception {
        long cuA = sell("01077791126");
        long cuB = partnerRow("01077791126");
        jdbc.sql("update memberships set started_on = :d where center_user_id in (:cus) and bundle_id is not null").param("d", today.minusDays(10)).param("cus", List.of(cuA, cuB)).update();
        LocalDate end = ((java.sql.Date) memberships(cuA).get(0).get("ended_on")).toLocalDate();
        long centerC = center(owner);
        long cuC = insert("insert into center_users (center_id, name, contact, joined_on, created_at, updated_at) values (" + centerC + ", '세 번째', '01077791126', '" + today + "', '" + now + "', '" + now + "')");
        // 휴회 지점(A)에는 이틀 떨어진 곳에 C 가 판 통합권이, 이용 지점(B)에는 맞닿은 곳에 회원권이 있다
        long[] soldByC = bundleSoldBy(centerC, cuC, cuA, end.plusDays(3), end.plusDays(32));
        long first = partnerMembership(cuB, "B 다음", end.plusDays(1), end.plusDays(30));
        long pause = num(data(call(asOwner(post("/api/owner/membership-pauses"), centerA, "{\"center_user_id\":" + cuA + ",\"started_on\":\"" + today.minusDays(1) + "\",\"ended_on\":\"" + today.plusDays(5) + "\",\"retro_reason\":\"테스트\"}"), 200)).get("id"));
        assertEquals(end.plusDays(8), dateOf(first, "started_on"));
        assertEquals(end.plusDays(8), dateOf(soldByC[1], "started_on"));
        assertNull(tx.execute(st -> pauses.release(pauses.find(pause))));
        // 1일만 쉬었으니 맞닿은 회원권은 1일, 이틀 떨어져 있던 통합권은 원래 날짜
        assertEquals(end.plusDays(2), dateOf(first, "started_on"));
        assertEquals(end.plusDays(3), dateOf(soldByC[0], "started_on"));
        assertEquals(end.plusDays(3), dateOf(soldByC[1], "started_on"));
    }

    /** A, B 에 같은 날(end) 끝나는 회원권과, 그 뒤 gap 일을 비우고 B 가 판 통합권. {A 명부, B 명부, 통합권 판매 행, 통합권 이용 행} */
    private long[] nextBundleSharedBy(int member, LocalDate end, int gap) throws Exception {
        call(asOwner(patch("/api/owner/center/branch-rules"), centerB, "{\"multi_pause_rule\":\"EXTEND\"}"), 200);
        return bundleRowsSharedBy(member, end, gap);
    }

    private long[] bundleRowsSharedBy(int member, LocalDate end, int gap) {
        long[] cu = new long[2];
        for (int i = 0; i < 2; i++) {
            long center = i == 0 ? centerA : centerB;
            cu[i] = insert("insert into center_users (center_id, name, contact, joined_on, created_at, updated_at) values (" + center + ", '두 지점', '0107779" + (3000 + member) + "', '" + today + "', '" + now + "', '" + now + "')");
            insert("insert into memberships (center_id, center_user_id, name, months, price, started_on, ended_on, pause_rule, created_at, updated_at) values (" + center + ", " + cu[i] + ", '일반', 1, 0, '" + today.minusDays(5) + "', '" + end + "', '" + ALLOWED + "', '" + now + "', '" + now + "')");
        }
        long[] bundle = bundleSoldBy(centerB, cu[1], cu[0], end.plusDays(1 + gap), end.plusDays(30 + gap));
        return new long[] {cu[0], cu[1], bundle[0], bundle[1]};
    }

    /** 오늘+from 부터 7일 휴회를 직접 등록(승인)한다 */
    private long approvePause(long center, long cu, int from) throws Exception {
        return num(data(call(asOwner(post("/api/owner/membership-pauses"), center, "{\"center_user_id\":" + cu + ",\"started_on\":\"" + today.plusDays(from) + "\",\"ended_on\":\"" + today.plusDays(from + 6) + "\"}"), 200)).get("id"));
    }

    private void assertBundle(long[] m, LocalDate startedOn, String message) {
        for (long id : new long[] {m[2], m[3]}) {
            assertEquals(startedOn, dateOf(id, "started_on"), message);
            assertEquals(startedOn.plusDays(29), dateOf(id, "ended_on"), message);
        }
    }

    @Test
    void twoCentersPausingPushTheNextBundleOnceInEitherOrder() throws Exception {
        LocalDate end = today.plusDays(30);
        int member = 0;
        // 같은 기간, 일부 겹침, 안 겹침
        for (int bFrom : new int[] {0, 4, 10}) {
            for (boolean aFirst : new boolean[] {true, false}) {
                long[] m = nextBundleSharedBy(member++, end, 0);
                if (aFirst) {
                    approvePause(centerA, m[0], 0);
                }
                approvePause(centerB, m[1], bFrom);
                if (!aFirst) {
                    approvePause(centerA, m[0], 0);
                }
                assertBundle(m, end.plusDays(8), "bFrom=" + bFrom + " aFirst=" + aFirst);
            }
        }
    }

    @Test
    void releasingEitherCenterKeepsTheBundleRightAfterTheLongerMembership() throws Exception {
        releaseBothWays(false);
    }

    @Test
    void releasingPausesFromBeforeHandOverKeepsTheBundleAfterBothBranches() throws Exception {
        releaseBothWays(true);
    }

    private void releaseBothWays(boolean handedOver) throws Exception {
        LocalDate end = today.plusDays(30);
        int member = 0;
        for (boolean aFirst : new boolean[] {true, false}) {
            for (boolean releaseAFirst : new boolean[] {true, false}) {
                long[] m = nextBundleSharedBy(member++, end, 0);
                long[] pause = new long[2];
                pause[aFirst ? 0 : 1] = approvePause(aFirst ? centerA : centerB, m[aFirst ? 0 : 1], 0);
                pause[aFirst ? 1 : 0] = approvePause(aFirst ? centerB : centerA, m[aFirst ? 1 : 0], 0);
                String message = "aFirst=" + aFirst + " releaseAFirst=" + releaseAFirst;
                if (handedOver) {
                    handOver(centerB);
                }
                long first = pause[releaseAFirst ? 0 : 1];
                long second = pause[releaseAFirst ? 1 : 0];
                assertNull(tx.execute(st -> pauses.release(pauses.find(first))));
                assertBundle(m, end.plusDays(8), message + " 다른 지점은 아직 휴회 중");
                assertNull(tx.execute(st -> pauses.release(pauses.find(second))));
                assertBundle(m, end.plusDays(1), message);
                jdbc.sql("update centers set owner_id = " + owner + " where id = " + centerB).update();
            }
        }
    }

    @Test
    void releasingAnOldPauseAfterOneBranchPausedAloneDoesNotOverlap() throws Exception {
        LocalDate end = today.plusDays(30);
        int member = 0;
        // 넘기기 전에 두 지점이 휴회하고, 넘긴 뒤 한 지점이 더 휴회한 다음 그 지점의 예전 휴회를 해제한다
        for (boolean aReleases : new boolean[] {true, false}) {
            long[] m = nextBundleSharedBy(member++, end, 0);
            long center = aReleases ? centerA : centerB;
            long cu = m[aReleases ? 0 : 1];
            long first = aReleases ? approvePause(centerB, m[1], 0) : approvePause(centerA, m[0], 0);
            long mine = approvePause(center, cu, 0);
            handOver(centerB);
            if (aReleases) {
                approvePause(centerA, cu, 7);
            } else {
                call(asOwner(post("/api/owner/membership-pauses"), other, centerB, "{\"center_user_id\":" + cu + ",\"started_on\":\"" + today.plusDays(7) + "\",\"ended_on\":\"" + today.plusDays(13) + "\"}"), 200);
            }
            assertNull(tx.execute(st -> pauses.release(pauses.find(mine))));
            for (int i = 0; i < 2; i++) {
                long centerUser = m[i];
                List<java.util.Map<String, Object>> rows = jdbc.sql("select started_on s, ended_on d from memberships where center_user_id = " + centerUser + " order by started_on, id").query().listOfRows();
                assertTrue(((java.sql.Date) rows.get(1).get("s")).after((java.sql.Date) rows.get(0).get("d")), "aReleases=" + aReleases + " 지점 " + i + " " + rows + " first=" + first);
            }
            jdbc.sql("update centers set owner_id = " + owner + " where id = " + centerB).update();
        }
    }

    @Test
    void aGapBeforeTheBundleIsKeptAndALaterPauseMovesItByItsWholeLength() throws Exception {
        LocalDate end = today.plusDays(30);
        long[] m = nextBundleSharedBy(0, end, 2);
        approvePause(centerA, m[0], 0);
        assertBundle(m, end.plusDays(8), "겹친 5일만");
        approvePause(centerB, m[1], 0);
        assertBundle(m, end.plusDays(10), "B 는 이틀 사이를 지키는 데 모자란 2일만");
        approvePause(centerB, m[1], 10);
        assertBundle(m, end.plusDays(17), "B 의 두 번째 휴회는 7일 모두");
    }

    @Test
    void aBundleAlreadyInUseIsNotMovedByARetroactivePauseAtTheOtherCenter() throws Exception {
        long cuA = insert("insert into center_users (center_id, name, contact, joined_on, created_at, updated_at) values (" + centerA + ", '소급', '01077794000', '" + today + "', '" + now + "', '" + now + "')");
        long cuB = insert("insert into center_users (center_id, name, contact, joined_on, created_at, updated_at) values (" + centerB + ", '소급', '01077794000', '" + today + "', '" + now + "', '" + now + "')");
        long plain = insert("insert into memberships (center_id, center_user_id, name, months, price, started_on, ended_on, pause_rule, created_at, updated_at) values (" + centerA + ", " + cuA + ", '일반', 1, 0, '" + today.minusDays(40) + "', '" + today.minusDays(3) + "', '" + ALLOWED + "', '" + now + "', '" + now + "')");
        long[] bundle = bundleSoldBy(centerB, cuB, cuA, today.minusDays(2), today.plusDays(27));
        call(asOwner(post("/api/owner/membership-pauses"), centerA, "{\"center_user_id\":" + cuA + ",\"started_on\":\"" + today.minusDays(9) + "\",\"ended_on\":\"" + today.minusDays(3) + "\",\"retro_reason\":\"사유\"}"), 200);
        assertEquals(today.plusDays(4), dateOf(plain, "ended_on"));
        assertEquals(today.minusDays(2), dateOf(bundle[0], "started_on"));
        assertEquals(today.minusDays(2), dateOf(bundle[1], "started_on"));
        assertEquals(today.plusDays(27), dateOf(bundle[1], "ended_on"));
    }

    private long memberRow(long center, String contact) {
        return insert("insert into center_users (center_id, name, contact, joined_on, created_at, updated_at) values (" + center + ", '휴회', '" + contact + "', '" + today + "', '" + now + "', '" + now + "')");
    }

    private long plainMembership(long center, long cu, LocalDate from, LocalDate to) {
        return insert("insert into memberships (center_id, center_user_id, name, months, price, started_on, ended_on, pause_rule, created_at, updated_at) values (" + center + ", " + cu + ", '일반', 1, 0, '" + from + "', '" + to + "', '" + ALLOWED + "', '" + now + "', '" + now + "')");
    }

    @Test
    void anEarlyReleasePutsBackAMembershipThatAlreadyOverlapped() throws Exception {
        call(asOwner(patch("/api/owner/center/branch-rules"), centerA, "{\"multi_pause_rule\":\"EXTEND\"}"), 200);
        long cu = memberRow(centerA, "01077794100");
        plainMembership(centerA, cu, today.minusDays(5), today.plusDays(5));
        long next = plainMembership(centerA, cu, today.plusDays(3), today.plusDays(32));
        long pause = approvePause(centerA, cu, 0);
        assertNull(tx.execute(st -> pauses.release(pauses.find(pause))));
        assertEquals(today.plusDays(3), dateOf(next, "started_on"));
        assertEquals(today.plusDays(32), dateOf(next, "ended_on"));
    }

    /** 두 지점의 일반 회원권 중 늦게 끝나는 날의 다음 날 (사이를 비우지 않은 통합권이 시작해야 하는 날) */
    private LocalDate dayAfterLatestPlain(long[] m) {
        return jdbc.sql("select max(ended_on) from memberships where center_user_id in (:cu) and id not in (:b)")
                .param("cu", List.of(m[0], m[1])).param("b", List.of(m[2], m[3])).query(java.sql.Date.class).single().toLocalDate().plusDays(1);
    }

    @Test
    void pausingAgainAfterAnEarlyReleaseLeavesNoGapBeforeTheBundle() throws Exception {
        LocalDate end = today.plusDays(30);
        int member = 20;
        for (boolean otherFirst : new boolean[] {false, true}) {
            for (boolean saleCenter : new boolean[] {true, false}) {
                for (int elapsed : new int[] {0, 3}) {
                    for (int again : new int[] {0, 3, 10}) {
                        long[] m = nextBundleSharedBy(member++, end, 0);
                        long cu = saleCenter ? m[1] : m[0];
                        long center = saleCenter ? centerB : centerA;
                        String message = "otherFirst=" + otherFirst + " saleCenter=" + saleCenter + " elapsed=" + elapsed + " again=" + again;
                        if (otherFirst) {
                            approvePause(saleCenter ? centerA : centerB, saleCenter ? m[0] : m[1], 0);
                        }
                        long first = approvePause(center, cu, 0);
                        assertBundle(m, end.plusDays(8), message + " 첫 휴회");
                        if (elapsed > 0) {
                            // 휴회를 시작하고 며칠이 지난 셈으로 당긴다
                            jdbc.sql("update membership_pauses set started_on = date_sub(started_on, interval :n day), ended_on = date_sub(ended_on, interval :n day) where id = :id")
                                    .param("n", elapsed).param("id", first).update();
                        }
                        assertNull(tx.execute(st -> pauses.release(pauses.find(first))));
                        assertBundle(m, dayAfterLatestPlain(m), message + " 조기 해제");
                        approvePause(center, cu, again);
                        assertBundle(m, dayAfterLatestPlain(m), message + " 다시 휴회");
                    }
                }
            }
        }
    }

    /** approvePause 와 같지만 거절되면 null (HTTP 를 거치지 않아 요청 제한에 걸리지 않는다) */
    private Long tryApprovePause(long center, long cu, int from) {
        return tx.execute(st -> {
            pauses.lock(pauses.linked(cu), List.of());
            String started = today.plusDays(from).toString();
            String ended = today.plusDays(from + 6).toString();
            if (pauses.rejectedMessage(cu, started, ended, null) != null) {
                return null;
            }
            jdbc.sql("insert into membership_pauses (center_id, center_user_id, status, started_on, ended_on, created_at, updated_at) values (:c, :u, 'PENDING', :s, :e, :n, :n)")
                    .param("c", center).param("u", cu).param("s", started).param("e", ended).param("n", now).update();
            long id = jdbc.sql("select last_insert_id()").query(Long.class).single();
            if (pauses.approve(pauses.find(id)) != null) {
                st.setRollbackOnly();
                return null;
            }
            return id;
        });
    }

    private String dump(long[] m) {
        StringBuilder sb = new StringBuilder();
        for (Object row : jdbc.sql("select id, center_id, started_on, ended_on from memberships where center_user_id in (:cu) order by id").param("cu", List.of(m[0], m[1])).query().listOfRows()) {
            sb.append(row).append(';');
        }
        for (Object row : jdbc.sql("select id, center_id, status, started_on, ended_on from membership_pauses where center_user_id in (:cu) order by id").param("cu", List.of(m[0], m[1])).query().listOfRows()) {
            sb.append("P").append(row).append(';');
        }
        return sb.toString();
    }

    /** 휴회 등록, 조기 해제를 어떤 순서로 해도 사이를 비우지 않은 통합권이 두 지점의 일반 회원권 바로 다음 날에서 시작한다 */
    @Test
    void anyOrderOfPausesAndEarlyReleasesKeepsTheBundleRightAfterTheLongestMembership() throws Exception {
        String[] ops = {"PA0", "PB0", "PA10", "PB10", "RA", "RB"};
        LocalDate end = today.plusDays(30);
        call(asOwner(patch("/api/owner/center/branch-rules"), centerB, "{\"multi_pause_rule\":\"EXTEND\"}"), 200);
        List<String> broken = new java.util.ArrayList<>();
        int member = 100;
        java.util.ArrayDeque<List<String>> queue = new java.util.ArrayDeque<>();
        queue.add(List.of());
        while (!queue.isEmpty() && broken.size() < 3) {
            List<String> seq = queue.poll();
            long[] m = bundleRowsSharedBy(member++, end, 0);
            Long[] active = new Long[2];
            boolean[] future = new boolean[2];
            boolean valid = true;
            StringBuilder trace = new StringBuilder();
            int step = 0;
            for (String op : seq) {
                step++;
                int c = op.charAt(1) == 'A' ? 0 : 1;
                if (op.charAt(0) == 'P') {
                    int from = op.endsWith("10") ? 10 : 0;
                    if (from == 10 ? future[c] : active[c] != null) {
                        valid = false;
                        break;
                    }
                    Long id = tryApprovePause(c == 0 ? centerA : centerB, m[c], from);
                    if (id == null) {
                        valid = false;
                        break;
                    }
                    if (from == 10) {
                        future[c] = true;
                    } else {
                        active[c] = id;
                    }
                } else {
                    if (active[c] == null) {
                        valid = false;
                        break;
                    }
                    long id = active[c];
                    assertNull(tx.execute(st -> pauses.release(pauses.find(id))));
                    active[c] = null;
                }
                trace.append(op).append(" => ").append(dump(m)).append("\n");
                LocalDate want = dayAfterLatestPlain(m);
                if (!want.equals(dateOf(m[2], "started_on")) || !want.equals(dateOf(m[3], "started_on"))) {
                    broken.add(String.join(",", seq.subList(0, step)) + " 통합권 " + dateOf(m[2], "started_on") + "/" + dateOf(m[3], "started_on") + " 기대 " + want + "\n" + trace + " NOW " + dump(m));
                    valid = false;
                    break;
                }
            }
            if (valid && seq.size() < 4) {
                for (String op : ops) {
                    List<String> next = new java.util.ArrayList<>(seq);
                    next.add(op);
                    queue.add(next);
                }
            }
        }
        assertEquals(List.of(), broken);
    }

    /**
     * 순서대로 실행한다. PA0 = A 지점이 오늘부터 7일 휴회, RB = B 지점의 첫 휴회 해제, H = 지점 B 를 다른 대표에게 넘김,
     * D3 = 3일이 지난 셈으로 당김. =a/b 는 그때 A, B 일반 회원권이 늘어난 일수이고 통합권 행은 각자 그 다음 날 시작해야 한다
     */
    private void handedOverSteps(int member, String steps) throws Exception {
        LocalDate end = today.plusDays(30);
        jdbc.sql("update centers set owner_id = " + owner + " where id = " + centerB).update();
        long[] m = bundleRowsSharedBy(member, end, 0);
        Map<String, Long> made = new java.util.HashMap<>();
        for (String op : steps.split(" ")) {
            if (op.equals("H")) {
                handOver(centerB);
            } else if (op.equals("D3") || op.equals("D10")) {
                jdbc.sql("update membership_pauses set started_on = date_sub(started_on, interval :n day), ended_on = date_sub(ended_on, interval :n day) where id in (:ids)")
                        .param("n", Integer.parseInt(op.substring(1))).param("ids", made.values()).update();
            } else if (op.startsWith("=")) {
                String[] days = op.substring(1).split("/");
                for (int i = 0; i < 2; i++) {
                    LocalDate plain = end.plusDays(Integer.parseInt(days[i]));
                    long bundle = m[i == 0 ? 3 : 2];
                    String message = steps + " / " + op + " 지점 " + "AB".charAt(i);
                    assertEquals(plain, ((java.sql.Date) jdbc.sql("select ended_on from memberships where center_user_id = " + m[i] + " and id <> " + bundle).query().singleRow().get("ended_on")).toLocalDate(), message);
                    assertEquals(plain.plusDays(1), dateOf(bundle, "started_on"), message);
                    assertEquals(plain.plusDays(30), dateOf(bundle, "ended_on"), message);
                }
            } else {
                int c = op.charAt(1) == 'A' ? 0 : 1;
                if (op.charAt(0) == 'P') {
                    Long id = tryApprovePause(c == 0 ? centerA : centerB, m[c], Integer.parseInt(op.substring(2)));
                    assertNotNull(id, steps + " " + op);
                    made.put(op.substring(1), id);
                } else {
                    long id = made.get(op.substring(1));
                    assertNull(tx.execute(st -> pauses.release(pauses.find(id))), steps + " " + op);
                }
            }
        }
    }

    @Test
    void releasingAroundAHandOverLeavesNoGapBeforeTheBundleAtEitherBranch() throws Exception {
        call(asOwner(patch("/api/owner/center/branch-rules"), centerB, "{\"multi_pause_rule\":\"EXTEND\"}"), 200);
        handedOverSteps(500, "PA0 H PB0 RA0 =0/7 RB0 =0/0");
        handedOverSteps(501, "PA0 H PB0 RB0 =7/0 RA0 =0/0");
        handedOverSteps(502, "PB0 H PA0 RB0 =7/0 RA0 =0/0");
        handedOverSteps(503, "PA0 PA10 H PB0 RA0 =7/7");
        handedOverSteps(504, "PA0 H PA10 RA0 =7/0 D10 RA10 =0/0");
        handedOverSteps(505, "PA0 H PB0 D3 RA0 =3/7");
        handedOverSteps(506, "PB0 D3 H PA0 RB0 RA0 =0/3");
        handedOverSteps(507, "PB0 H PA0 RA0 =0/7 RB0 =0/0");
        handedOverSteps(508, "PA0 D3 H PB0 RA0 RB0 =3/0");
    }

    private String retroMessage(long cu, LocalDate from, LocalDate to) {
        return tx.execute(st -> pauses.rejectedMessage(cu, from.toString(), to.toString(), null));
    }

    @Test
    void aVisitKeptOnlyAtTheUsageCenterHoldsARetroactivePauseAtTheSaleCenter() throws Exception {
        call(asOwner(patch("/api/owner/center/branch-rules"), centerB, "{\"multi_pause_rule\":\"EXTEND\"}"), 200);
        long[] m = bundleRowsSharedBy(330, today.plusDays(30), 0);
        // 통합권을 이미 쓰는 중으로 당기고, 이용 지점(A)에만 마지막 방문일이 남은 탈퇴 회원
        jdbc.sql("update memberships set started_on = :s, ended_on = :e where id in (:ids)").param("s", today.minusDays(10).toString()).param("e", today.plusDays(19).toString()).param("ids", List.of(m[2], m[3])).update();
        jdbc.sql("update center_users set last_visited_on = :d where id = :id").param("d", today.minusDays(5).toString()).param("id", m[0]).update();
        String held = retroMessage(m[1], today.minusDays(5), today.minusDays(5));
        assertTrue(held != null && held.contains("분리 보관"), String.valueOf(held));
        assertTrue(retroMessage(m[1], today.minusDays(7), today.minusDays(6)) != null);
        // 방문일 다음 날부터는 허용
        assertNull(retroMessage(m[1], today.minusDays(4), today.minusDays(4)));
        // 환불해 이용 기간이 소급 기간 앞에서 끝났으면 그 방문일은 보지 않는다
        jdbc.sql("update memberships set refunded_at = :r where id = :id").param("r", today.minusDays(8) + " 10:00:00").param("id", m[3]).update();
        assertNull(retroMessage(m[1], today.minusDays(5), today.minusDays(5)));
        // 통합권 이용 기간이 소급 기간과 겹치지 않아도 보지 않는다
        long[] other = bundleRowsSharedBy(331, today.plusDays(30), 0);
        jdbc.sql("update memberships set started_on = :s, ended_on = :e where id in (:ids)").param("s", today.minusDays(40).toString()).param("e", today.minusDays(20).toString()).param("ids", List.of(other[2], other[3])).update();
        jdbc.sql("update center_users set last_visited_on = :d where id = :id").param("d", today.minusDays(5).toString()).param("id", other[0]).update();
        assertNull(retroMessage(other[1], today.minusDays(5), today.minusDays(5)));
    }

    @Test
    void anAdminDelayedPlainMembershipKeepsItsGapWhenTheNextPauseMovesIt() throws Exception {
        call(asOwner(patch("/api/owner/center/branch-rules"), centerA, "{\"multi_pause_rule\":\"EXTEND\"}"), 200);
        long cu = insert("insert into center_users (center_id, name, contact, joined_on, created_at, updated_at) values (" + centerA + ", '간격', '01077793350', '" + today + "', '" + now + "', '" + now + "')");
        String tail = ", '" + ALLOWED + "', '" + now + "', '" + now + "')";
        String cols = "insert into memberships (center_id, center_user_id, name, months, price, started_on, ended_on, pause_rule, created_at, updated_at) values (" + centerA + ", " + cu + ", '일반', 1, 0, ";
        long first = insert(cols + "'" + today.minusDays(5) + "', '" + today.plusDays(10) + "'" + tail);
        long second = insert(cols + "'" + today.plusDays(11) + "', '" + today.plusDays(40) + "'" + tail);
        assertNotNull(tryApprovePause(centerA, cu, 0));
        assertEquals(today.plusDays(18), dateOf(second, "started_on"));
        // 관리자가 두 번째 회원권의 시작과 끝을 하루 늦춰 사이를 비운다
        jdbc.sql("update memberships set started_on = date_add(started_on, interval 1 day), ended_on = date_add(ended_on, interval 1 day) where id = :id").param("id", second).update();
        assertNotNull(tryApprovePause(centerA, cu, 7));
        assertEquals(today.plusDays(24), dateOf(first, "ended_on"));
        assertEquals(today.plusDays(26), dateOf(second, "started_on"), "사이를 비운 하루가 줄지 않는다");
    }

    @Test
    void releasingTheLaterOfTwoSeparatePausesBringsTheBundleBack() throws Exception {
        LocalDate end = today.plusDays(30);
        long[] m = nextBundleSharedBy(0, end, 0);
        long first = approvePause(centerB, m[1], 0);
        long second = approvePause(centerA, m[0], 10);
        assertNull(tx.execute(st -> pauses.release(pauses.find(first))));
        assertBundle(m, end.plusDays(8), "A 의 휴회가 남아 있다");
        // 열흘이 지난 셈으로 두 휴회를 당겨 두 번째를 진행 중으로 만든다
        jdbc.sql("update membership_pauses set started_on = date_sub(started_on, interval 10 day), ended_on = date_sub(ended_on, interval 10 day) where id in (:ids)").param("ids", List.of(first, second)).update();
        assertNull(tx.execute(st -> pauses.release(pauses.find(second))));
        assertBundle(m, end.plusDays(1), "둘 다 해제");
    }

    @Test
    void aMembershipShiftedByLessStillStartsAfterTheBundleThatGrew() throws Exception {
        call(asOwner(patch("/api/owner/center/branch-rules"), centerB, "{\"multi_pause_rule\":\"EXTEND\"}"), 200);
        LocalDate end = today.plusDays(10);
        int member = 0;
        for (boolean aFirst : new boolean[] {true, false}) {
            String contact = "0107779420" + member++;
            long cuA = memberRow(centerA, contact);
            long cuB = memberRow(centerB, contact);
            plainMembership(centerB, cuB, today.minusDays(5), end);
            long[] bundle = bundlePair(cuA, cuB, end.plusDays(1), end.plusDays(30));
            long after = plainMembership(centerB, cuB, end.plusDays(31), end.plusDays(60));
            // A 는 통합권을 쓰는 날짜를, B 는 오늘부터 7일을 쉰다
            if (aFirst) {
                approvePause(centerA, cuA, 18);
            }
            approvePause(centerB, cuB, 0);
            if (!aFirst) {
                approvePause(centerA, cuA, 18);
            }
            assertEquals(end.plusDays(44), dateOf(bundle[1], "ended_on"), "aFirst=" + aFirst);
            assertEquals(end.plusDays(45), dateOf(after, "started_on"), "aFirst=" + aFirst);
        }
    }

    private void checkIn(long user, long center, int expected) throws Exception {
        String code = jdbc.sql("select check_in_code from centers where id = :id").param("id", center).query(String.class).single();
        Map<String, Object> res = call(post("/api/check-ins").header("Authorization", "Bearer " + jwt.issue(AccountType.USER, user, "http://x/")).header("X-Real-IP", "10.9.9." + IP.getAndIncrement())
                .header("X-Center-Id", String.valueOf(center)).contentType("application/json").content("{\"check_in_code\":\"" + code + "\"}"), expected);
        if (expected == 403) {
            assertTrue(String.valueOf(res.get("message")).startsWith("휴회 중에는 체크인할 수 없어요"), String.valueOf(res));
        }
    }

    /** {회원 id, 명부 행 id} */
    private long[] linkedUser(String contact, long center) {
        long user = insert("insert into users (name, contact, created_at, updated_at) values ('" + TAG + "', '" + contact + "', '" + now + "', '" + now + "')");
        return new long[] {user, insert("insert into center_users (center_id, user_id, name, contact, joined_on, linked_at, created_at, updated_at) values (" + center + ", " + user + ", '연동', '" + contact + "', '" + today + "', '" + now + "', '" + now + "', '" + now + "')")};
    }

    private long ptTicket(long center, long cu) {
        return insert("insert into pt_tickets (center_id, center_user_id, trainer_id, name, type, lesson_count, lesson_minutes, price, started_on, expired_on, pause_rule, created_at, updated_at) values (" + center + ", " + cu + ", " + trainer + ", 'PT', 'PAID', 10, 60, 0, '" + today.minusDays(3) + "', '" + today.plusDays(20) + "', '" + ALLOWED + "', '" + now + "', '" + now + "')");
    }

    /** 예전에 승인해 둔 PT 만의 휴회는 통합 회원권 입장을 막지 않는다 */
    @Test
    void partnerCheckInStaysOpenForAnOldPtOnlyPause() throws Exception {
        long[] member = linkedUser("01077792222", centerA);
        call(asOwner(patch("/api/owner/center-users/" + member[1]), centerA, saleBody("연동", "01077792222", productBundle, true)), 200);
        long cuB = partnerRow("01077792222");
        long ticket = ptTicket(centerB, cuB);
        insert("insert into membership_pauses (center_id, center_user_id, status, started_on, ended_on, items, created_at, updated_at) values (" + centerB + ", " + cuB + ", 'APPROVED', '" + today + "', '" + today.plusDays(2) + "', '[{\"kind\":\"pt_ticket\",\"id\":" + ticket + "}]', '" + now + "', '" + now + "')");
        checkIn(member[0], centerB, 200);
    }

    // ---- 휴회와 PT ----

    private String expiredOn(long ticket) {
        return jdbc.sql("select cast(expired_on as char) from pt_tickets where id = :id").param("id", ticket).query(String.class).single();
    }

    private String lessonStatus(long lesson) {
        return jdbc.sql("select status from lessons where id = :id").param("id", lesson).query(String.class).single();
    }

    private long lesson(long center, long cu, long ticket, int round, LocalDate on) {
        return insert("insert into lessons (center_id, center_user_id, trainer_id, pt_ticket_id, round, scheduled_started_at, scheduled_ended_at, status, created_at, updated_at) values (" + center + ", " + cu + ", " + trainer + ", " + ticket + ", " + round + ", '" + on + " 10:00:00', '" + on + " 11:00:00', 'SCHEDULED', '" + now + "', '" + now + "')");
    }

    private long notices(String type, String kind, long account) {
        return jdbc.sql("select count(*) from notifications where account_type = :a and account_id = :id and type = :t").param("a", type).param("id", account).param("t", kind).query(Long.class).single();
    }

    @Test
    void aPausedBundleStopsThePartnersPeriodPtAndCancelsItsLessons() throws Exception {
        long[] member = linkedUser("01077795555", centerA);
        long cuA = member[1];
        call(asOwner(patch("/api/owner/center-users/" + cuA), centerA, saleBody("연동", "01077795555", productBundle, true)), 200);
        long cuB = partnerRow("01077795555");
        long period = ptTicket(centerB, cuB);
        long endless = ptTicket(centerB, cuB);
        jdbc.sql("update pt_tickets set expired_on = '9999-12-31' where id = :id").param("id", endless).update();
        long inPause = lesson(centerB, cuB, period, 1, today.plusDays(1));
        long endlessInPause = lesson(centerB, cuB, endless, 1, today.plusDays(2));
        long after = lesson(centerB, cuB, period, 2, today.plusDays(10));
        // 이용 지점에서는 PT 만 멈출 수 없다
        assertEquals("통합 회원권은 구매한 지점에서 휴회해 주세요.", call(asOwner(post("/api/owner/membership-pauses"), centerB, pauseBody(cuB, 3)), 403).get("message"));

        long pause = num(data(call(asOwner(post("/api/owner/membership-pauses"), centerA, pauseBody(cuA, 5)), 200)).get("id"));
        assertEquals(today.plusDays(25).toString(), expiredOn(period));
        assertEquals("9999-12-31", expiredOn(endless));
        assertEquals("CANCELED", lessonStatus(inPause));
        assertEquals("CANCELED", lessonStatus(endlessInPause));
        assertEquals("SCHEDULED", lessonStatus(after));
        assertTrue(pauses.blocked(cuB, today.plusDays(4)));
        assertFalse(pauses.blocked(cuB, today.plusDays(5)));
        checkIn(member[0], centerB, 403);
        assertTrue(notices("trainer", "MEMBER_PAUSED", trainer) > 0, "담당 트레이너에게 알린다");
        assertTrue(notices("user", "PAUSE_DECIDED", member[0]) > 0, "회원에게 알린다");
        // 첫날 바로 해제하면 늘어난 날을 모두 돌려받는다
        assertNull(tx.execute(st -> pauses.release(pauses.find(pause))));
        assertEquals(today.plusDays(20).toString(), expiredOn(period));
        assertFalse(pauses.blocked(cuB, today));
    }

    @Test
    void partnersOwnMembershipKeepsItsPtRunningOnThoseDays() throws Exception {
        long cuA = sell("01077796666");
        long cuB = partnerRow("01077796666");
        insert("insert into memberships (center_id, center_user_id, name, months, price, started_on, ended_on, created_at, updated_at) values (" + centerB + ", " + cuB + ", '지점 것', 1, 0, '" + today + "', '" + today.plusDays(1) + "', '" + now + "', '" + now + "')");
        long period = ptTicket(centerB, cuB);
        call(asOwner(post("/api/owner/membership-pauses"), centerA, pauseBody(cuA, 5)), 200);
        assertEquals(today.plusDays(23).toString(), expiredOn(period));
        assertFalse(pauses.blocked(cuB, today.plusDays(1)));
        assertTrue(pauses.blocked(cuB, today.plusDays(2)));
    }

    @Test
    void ptAloneCannotBePausedAndDoesNotLetTheMemberIn() throws Exception {
        long[] member = linkedUser("01077797777", centerA);
        ptTicket(centerA, member[1]);
        assertEquals("PT만 따로 휴회할 수 없어요. 이용 중인 회원권과 함께 휴회돼요.", call(asOwner(post("/api/owner/membership-pauses"), centerA, pauseBody(member[1], 3)), 403).get("message"));
        String code = jdbc.sql("select check_in_code from centers where id = :id").param("id", centerA).query(String.class).single();
        Map<String, Object> refused = call(post("/api/check-ins").header("Authorization", "Bearer " + jwt.issue(AccountType.USER, member[0], "http://x/")).header("X-Real-IP", "10.9.9." + IP.getAndIncrement())
                .header("X-Center-Id", String.valueOf(centerA)).contentType("application/json").content("{\"check_in_code\":\"" + code + "\"}"), 403);
        assertEquals("등록된 회원권이 없어요", refused.get("message"));
    }

    // ---- PT 기간 ----

    @Test
    void ptPeriodCountsTheStartDayAsDayOneInBothSales() throws Exception {
        LocalDate start = LocalDate.of(2027, 1, 6);
        assertEquals(LocalDate.of(2027, 2, 4), PtPeriod.expiredOn(start, 30, 0));
        assertEquals(LocalDate.of(2027, 2, 5), PtPeriod.expiredOn(start, null, 1));
        assertEquals(PtPeriod.NO_END, PtPeriod.expiredOn(start, 0, 0));

        // 상품 응답에 담당 트레이너 연락처가 들어간다. 가입한 계정에는 항상 있다
        jdbc.sql("update trainers set contact = '01077770000' where id = :id").param("id", trainer).update();
        insert("insert into center_trainers (center_id, trainer_id, status, joined_on, created_at, updated_at) values (" + centerA + ", " + trainer + ", 'ACTIVE', '" + today + "', '" + now + "', '" + now + "')");
        String product = "{\"trainer_id\":" + trainer + ",\"name\":\"30일권\",\"lesson_count\":10,\"price\":100000,\"valid_days\":";
        Map<String, Object> days = data(call(asOwner(post("/api/owner/pt-products"), centerA, product + "30}"), 200));
        assertEquals(30, num(days.get("valid_days")));
        assertEquals(0, num(days.get("valid_months")));
        Map<String, Object> endless = data(call(asOwner(post("/api/owner/pt-products"), centerA, product + "0}"), 200));
        // 개월도 일수도 없으면 받지 않는다
        call(asOwner(post("/api/owner/pt-products"), centerA, product + "null}"), 422);

        // 현장 판매
        for (Object[] sale : new Object[][] {{days, today.plusDays(29)}, {endless, PtPeriod.NO_END}}) {
            long cu = insert("insert into center_users (center_id, name, contact, joined_on, created_at, updated_at) values (" + centerA + ", '현장', '0107779" + (1000 + IP.getAndIncrement()) + "', '" + today + "', '" + now + "', '" + now + "')");
            call(asOwner(post("/api/owner/center-users/" + cu + "/pt-sales"), centerA, "{\"pt_product_id\":" + num(((Map<?, ?>) sale[0]).get("id")) + ",\"seller_trainer_id\":" + trainer + ",\"method\":\"CARD\"}"), 200);
            assertEquals(sale[1].toString(), expiredOn(jdbc.sql("select id from pt_tickets where center_user_id = :c").param("c", cu).query(Long.class).single()));
        }

        // 관리자가 일수, 기간 없는 상품을 고쳐도 기간은 그대로다
        for (Map<String, Object> p : List.of(days, endless)) {
            call(asAdmin(patch("/api/admin/pt-products/" + num(p.get("id"))), "{\"name\":\"30일권\",\"lesson_count\":10,\"lesson_minutes\":60,\"price\":100000,\"valid_months\":0,\"is_visible\":1}"), 200);
            assertEquals(num(p.get("valid_days")), jdbc.sql("select valid_days from pt_products where id = :id").param("id", num(p.get("id"))).query(Long.class).single().longValue());
        }

        // 앱 예약 수락
        long cu = insert("insert into center_users (center_id, name, contact, joined_on, created_at, updated_at) values (" + centerA + ", '앱', '01077798888', '" + today + "', '" + now + "', '" + now + "')");
        String at = today.plusDays(2) + " 10:00:00";
        long booking = insert("insert into pt_bookings (center_id, center_user_id, trainer_id, pt_product_id, product_name, lesson_minutes, scheduled_started_at, scheduled_ended_at, status, created_at, updated_at) values (" + centerA + ", " + cu + ", " + trainer + ", " + num(days.get("id")) + ", '30일권', 60, '" + at + "', '" + today.plusDays(2) + " 11:00:00', 'PENDING', '" + now + "', '" + now + "')");
        call(patch("/api/trainer/pt-bookings/" + booking + "/accept").header("Authorization", "Bearer " + jwt.issue(AccountType.TRAINER, trainer, "http://x/")).header("X-Real-IP", "10.9.9." + IP.getAndIncrement()).header("X-Center-Id", String.valueOf(centerA)), 200);
        assertEquals(today.plusDays(29).toString(), expiredOn(jdbc.sql("select id from pt_tickets where center_user_id = :c").param("c", cu).query(Long.class).single()));

        // 결제한 신청은 상품이 아니라 주문 때의 기간으로 만든다
        assertEquals(today.plusDays(9).toString(), acceptPaid(num(days.get("id")), 10, 3));
        assertEquals("9999-12-31", acceptPaid(num(days.get("id")), 0, 4));
    }

    /** 결제 주문이 있는 앱 신청을 수락해 만든 이용권의 만료일 */
    private String acceptPaid(long product, int validDays, int daysAhead) throws Exception {
        long cu = insert("insert into center_users (center_id, name, contact, joined_on, created_at, updated_at) values (" + centerA + ", '결제', '0107778" + (1000 + IP.getAndIncrement()) + "', '" + today + "', '" + now + "', '" + now + "')");
        LocalDate on = today.plusDays(daysAhead);
        long booking = insert("insert into pt_bookings (center_id, center_user_id, trainer_id, pt_product_id, product_name, lesson_minutes, scheduled_started_at, scheduled_ended_at, status, created_at, updated_at) values (" + centerA + ", " + cu + ", " + trainer + ", " + product + ", '30일권', 60, '" + on + " 10:00:00', '" + on + " 11:00:00', 'PENDING', '" + now + "', '" + now + "')");
        insert("insert into pt_booking_orders (order_id, center_id, center_user_id, trainer_id, pt_product_id, order_name, amount, lesson_count, lesson_minutes, valid_months, valid_days, date, start_time, pt_booking_id, confirmed_at, created_at, updated_at) values ('" + TAG + System.nanoTime() + "', " + centerA + ", " + cu + ", " + trainer + ", " + product + ", '30일권', 100000, 10, 60, 0, " + validDays + ", '" + on + "', '10:00', " + booking + ", '" + now + "', '" + now + "', '" + now + "')");
        call(patch("/api/trainer/pt-bookings/" + booking + "/accept").header("Authorization", "Bearer " + jwt.issue(AccountType.TRAINER, trainer, "http://x/")).header("X-Real-IP", "10.9.9." + IP.getAndIncrement()).header("X-Center-Id", String.valueOf(centerA)), 200);
        return expiredOn(jdbc.sql("select id from pt_tickets where center_user_id = :c").param("c", cu).query(Long.class).single());
    }

    @Test
    void ptFollowsTheMembershipPauseWhateverItsOwnRuleSays() throws Exception {
        long[] member = linkedUser("01077799999", centerA);
        long cu = member[1];
        insert("insert into memberships (center_id, center_user_id, name, months, price, started_on, ended_on, pause_rule, created_at, updated_at) values (" + centerA + ", " + cu + ", '지금 것', 1, 0, '" + today.minusDays(5) + "', '" + today.plusDays(20) + "', '" + ALLOWED + "', '" + now + "', '" + now + "')");
        long period = ptTicket(centerA, cu);
        jdbc.sql("update pt_tickets set pause_rule = '{\"is_allowed\":0}' where id = :id").param("id", period).update();
        long endless = ptTicket(centerA, cu);
        jdbc.sql("update pt_tickets set expired_on = '9999-12-31' where id = :id").param("id", endless).update();
        long inPause = lesson(centerA, cu, endless, 1, today.plusDays(1));
        call(asOwner(post("/api/owner/membership-pauses"), centerA, pauseBody(cu, 3)), 200);
        assertEquals(today.plusDays(23).toString(), expiredOn(period));
        assertEquals("9999-12-31", expiredOn(endless));
        assertEquals("CANCELED", lessonStatus(inPause));
        assertTrue(notices("trainer", "MEMBER_PAUSED", trainer) > 0, "담당 트레이너에게 알린다");
    }

    @Test
    void partnerCheckInsCountForRetroactivePauseOnlyInsideTheBundlePeriod() throws Exception {
        call(asOwner(patch("/api/owner/center/branch-rules"), centerA, "{\"multi_pause_rule\":\"EXTEND\"}"), 200);
        long cuA = insert("insert into center_users (center_id, name, contact, joined_on, created_at, updated_at) values (" + centerA + ", '소급', '01077790003', '" + today + "', '" + now + "', '" + now + "')");
        long cuB = insert("insert into center_users (center_id, name, contact, joined_on, created_at, updated_at) values (" + centerB + ", '소급', '01077790003', '" + today + "', '" + now + "', '" + now + "')");
        long sale = insert("insert into memberships (center_id, center_user_id, name, months, price, started_on, ended_on, pause_rule, created_at, updated_at) values (" + centerA + ", " + cuA + ", '통합', 1, 100000, '" + today.minusDays(100) + "', '" + today.plusDays(20) + "', '" + ALLOWED + "', '" + now + "', '" + now + "')");
        jdbc.sql("update memberships set bundle_id = id where id = :id").param("id", sale).update();
        long usage = insert("insert into memberships (center_id, center_user_id, name, months, price, started_on, ended_on, pause_rule, bundle_id, created_at, updated_at) values (" + centerB + ", " + cuB + ", '통합', 1, 0, '" + today.minusDays(100) + "', '" + today.plusDays(20) + "', '" + ALLOWED + "', " + sale + ", '" + now + "', '" + now + "')");
        insert("insert into memberships (center_id, center_user_id, name, months, price, started_on, ended_on, pause_rule, created_at, updated_at) values (" + centerA + ", " + cuA + ", '일반', 1, 0, '" + today.minusDays(30) + "', '" + today.plusDays(30) + "', '" + ALLOWED + "', '" + now + "', '" + now + "')");
        String at = today.minusDays(10) + " 10:00:00";
        insert("insert into check_ins (center_id, center_user_id, method, checked_in_at, checked_in_on, created_at, updated_at) values (" + centerB + ", " + cuB + ", 'QR', '" + at + "', '" + today.minusDays(10) + "', '" + at + "', '" + at + "')");
        String body = "{\"center_user_id\":" + cuA + ",\"started_on\":\"" + today.minusDays(12) + "\",\"ended_on\":\"" + today.minusDays(8) + "\",\"retro_reason\":\"사유\"}";
        // 통합권을 쓰던 기간의 제휴 지점 출석은 이용 기록이라 소급 휴회를 막는다
        Map<String, Object> refused = call(asOwner(post("/api/owner/membership-pauses"), centerA, body), 403);
        assertTrue(String.valueOf(refused.get("message")).contains("이용 기록이 있어 보류했어요"), String.valueOf(refused));
        // 통합권이 그 출석 전에 끝났으면 상관없다
        jdbc.sql("update memberships set ended_on = :e where id in (:a, :b)").param("e", today.minusDays(80)).param("a", sale).param("b", usage).update();
        call(asOwner(post("/api/owner/membership-pauses"), centerA, body), 200);
    }

    @Test
    void sellerMustHaveAskedConsentForTheCurrentPartner() throws Exception {
        String stale = saleBody("홍길동", "01077790004", productBundle, true).replaceAll("}$", ",\"partner_center_id\":" + centerX + "}");
        Map<String, Object> refused = call(asOwner(post("/api/owner/center-users"), centerA, stale), 403);
        assertTrue(String.valueOf(refused.get("message")).contains("이용 지점이 바뀌었어요"), String.valueOf(refused));
        assertEquals(0L, jdbc.sql("select count(*) from center_users where contact = '01077790004'").query(Long.class).single());
        // 상품에 이용 지점이 없어졌는데 화면이 예전 이용 지점으로 동의를 받았어도 막는다
        String plain = saleBody("홍길동", "01077790004", productPlain, false).replaceAll("}$", ",\"partner_center_id\":" + centerB + "}");
        call(asOwner(post("/api/owner/center-users"), centerA, plain), 403);
        // 같은 이용 지점이면 되고, 보내지 않아도 지금처럼 된다
        call(asOwner(post("/api/owner/center-users"), centerA, saleBody("홍길동", "01077790004", productBundle, true).replaceAll("}$", ",\"partner_center_id\":" + centerB + "}")), 200);
        call(asOwner(post("/api/owner/center-users"), centerA, saleBody("김철수", "01077790005", productBundle, true)), 200);
    }

    // ---- 해지, 환불 진행 기록 ----

    private long payment(long center, long cu) {
        return insert("insert into payments (center_id, center_user_id, product_name, amount, method, status, paid_at, created_at, updated_at) values (" + center + ", " + cu + ", '상품', 30000, 'CARD', 'PAID', '" + now + "', '" + now + "', '" + now + "')");
    }

    @Test
    @SuppressWarnings("unchecked")
    void refundRecordsPileUpInOrderAndLeaveThePaymentAlone() throws Exception {
        long cu = insert("insert into center_users (center_id, name, contact, joined_on, created_at, updated_at) values (" + centerA + ", '환불', '01077786666', '" + today + "', '" + now + "', '" + now + "')");
        long pay = payment(centerA, cu);
        long quiet = payment(centerA, cu);
        String url = "/api/owner/payments/" + pay + "/refund-records";
        assertEquals(List.of(), call(asOwner(get(url), centerA, null), 200).get("data"));
        // 입력 검사
        for (String bad : new String[] {"{\"memo\":\"접수\"}", "{\"status\":\"FOO\",\"memo\":\"접수\"}", "{\"status\":\"RECEIVED\"}", "{\"status\":\"RECEIVED\",\"memo\":\"" + "가".repeat(1001) + "\"}",
                "{\"status\":\"RECEIVED\",\"memo\":\"접수\",\"used_center_id\":" + centerX + "}", "{\"status\":\"RECEIVED\",\"memo\":\"접수\",\"used_center_id\":\"abc\"}"}) {
            call(asOwner(post(url), centerA, bad), 422);
        }
        Map<String, Object> first = data(call(asOwner(post(url), centerA, "{\"status\":\"RECEIVED\",\"memo\":\"전화로 접수\",\"used_center_id\":" + centerB + "}"), 200));
        assertEquals("RECEIVED", first.get("status"));
        assertEquals(centerB, num(((Map<String, Object>) first.get("used_center")).get("id")));
        assertEquals(TAG, ((Map<String, Object>) first.get("used_center")).get("name"));
        Map<String, Object> second = data(call(asOwner(post(url), centerA, "{\"status\":\"DONE\",\"memo\":\"처리 끝\"}"), 200));
        assertNull(second.get("used_center"));
        List<Map<String, Object>> list = (List<Map<String, Object>>) call(asOwner(get(url), centerA, null), 200).get("data");
        assertEquals(List.of("RECEIVED", "DONE"), list.stream().map(m -> m.get("status")).toList(), "오래된 순");
        assertEquals("PAID", jdbc.sql("select status from payments where id = :id").param("id", pay).query(String.class).single(), "결제는 바뀌지 않는다");
        // 검토 항목: 담당 지점은 이 대표의 지점, 날짜와 금액은 형식을 본다. 결제는 그대로다
        for (String bad : new String[] {"\"charge_center_id\":" + centerX, "\"received_on\":\"2027-02-30\"", "\"refund_amount\":-1"}) {
            call(asOwner(post(url), centerA, "{\"status\":\"DONE\",\"memo\":\"끝\"," + bad + "}"), 422);
        }
        Map<String, Object> detailed = data(call(asOwner(post(url), centerA, "{\"status\":\"DONE\",\"memo\":\"끝\",\"charge_center_id\":" + centerB
                + ",\"received_on\":\"2027-01-02\",\"processed_on\":\"2027-01-05\",\"review_result\":\"일부 환불\",\"used_portion\":\"10회 중 3회\",\"deduction_basis\":\"사용분 차감\",\"refund_amount\":70000}"), 200));
        assertEquals("2027-01-02", detailed.get("received_on"));
        assertEquals("2027-01-05", detailed.get("processed_on"));
        assertEquals("10회 중 3회", detailed.get("used_portion"));
        assertEquals(70000L, num(detailed.get("refund_amount")));
        assertEquals(centerB, num(((Map<String, Object>) detailed.get("charge_center")).get("id")));
        assertEquals("PAID", jdbc.sql("select status from payments where id = :id").param("id", pay).query(String.class).single());
        // 결제 목록에 건수가 실린다
        List<Map<String, Object>> payments = (List<Map<String, Object>>) call(asOwner(get("/api/owner/payments?per_page=50"), centerA, null), 200).get("data");
        assertEquals(3L, num(payments.stream().filter(m -> num(m.get("id")) == pay).findFirst().orElseThrow().get("refund_record_count")));
        assertEquals(0L, num(payments.stream().filter(m -> num(m.get("id")) == quiet).findFirst().orElseThrow().get("refund_record_count")));
    }

    @Test
    void refundRecordsAreOnlyForTheCurrentCentersPayments() throws Exception {
        long cuB = insert("insert into center_users (center_id, name, contact, joined_on, created_at, updated_at) values (" + centerB + ", '다른 지점', '01077787777', '" + today + "', '" + now + "', '" + now + "')");
        long payB = payment(centerB, cuB);
        String url = "/api/owner/payments/" + payB + "/refund-records";
        call(asOwner(get(url), centerA, null), 403);
        call(asOwner(post(url), centerA, "{\"status\":\"RECEIVED\",\"memo\":\"접수\"}"), 403);
        call(asOwner(post(url), centerB, "{\"status\":\"RECEIVED\",\"memo\":\"접수\"}"), 200);
        // 다른 대표는 이 센터를 쓸 수 없다
        call(asOwner(get(url), other, centerB, null), 403);
        call(asOwner(get("/api/owner/payments/999999999/refund-records"), centerA, null), 404);
    }

    // ---- 발급, 신청, 해제 때의 휴회와 PT 기간 ----

    private long ptProduct(long center, int validDays) {
        jdbc.sql("update trainers set contact = '01077770000' where id = :id").param("id", trainer).update();
        insert("insert into center_trainers (center_id, trainer_id, status, joined_on, created_at, updated_at) values (" + center + ", " + trainer + ", 'ACTIVE', '" + today + "', '" + now + "', '" + now + "')");
        return insert("insert into pt_products (center_id, trainer_id, name, type, lesson_count, lesson_minutes, price, valid_months, valid_days, is_visible, `order`, created_at, updated_at) values (" + center + ", " + trainer + ", '기간권', 'NORMAL', 10, 60, 100000, 0, " + validDays + ", 1, 1, '" + now + "', '" + now + "')");
    }

    private void membershipOf(long center, long cu) {
        plainMembership(center, cu, today.minusDays(5), today.plusDays(60));
    }

    private long pause(long cu, int from, int to) throws Exception {
        return num(data(call(asOwner(post("/api/owner/membership-pauses"), centerA, "{\"center_user_id\":" + cu + ",\"started_on\":\"" + today.plusDays(from) + "\",\"ended_on\":\"" + today.plusDays(to) + "\"}"), 200)).get("id"));
    }

    private long ptSale(long center, long cu, long product) throws Exception {
        call(asOwner(post("/api/owner/center-users/" + cu + "/pt-sales"), center, "{\"pt_product_id\":" + product + ",\"seller_trainer_id\":" + trainer + ",\"method\":\"CARD\"}"), 200);
        return jdbc.sql("select max(id) from pt_tickets where center_user_id = :c").param("c", cu).query(Long.class).single();
    }

    private String release(long pause) {
        return tx.execute(st -> pauses.release(pauses.find(pause)));
    }

    private Map<String, Object> accept(long booking, int status) throws Exception {
        return call(patch("/api/trainer/pt-bookings/" + booking + "/accept").header("Authorization", "Bearer " + jwt.issue(AccountType.TRAINER, trainer, "http://x/")).header("X-Real-IP", "10.9.9." + IP.getAndIncrement()).header("X-Center-Id", String.valueOf(centerA)), status);
    }

    private long pendingProductBooking(long cu, long product, LocalDate on) {
        return insert("insert into pt_bookings (center_id, center_user_id, trainer_id, pt_product_id, product_name, lesson_minutes, scheduled_started_at, scheduled_ended_at, status, created_at, updated_at) values (" + centerA + ", " + cu + ", " + trainer + ", " + product + ", '기간권', 60, '" + on + " 10:00:00', '" + on + " 11:00:00', 'PENDING', '" + now + "', '" + now + "')");
    }

    @Test
    @SuppressWarnings("unchecked")
    void aDayProductTakesOnlyLessonsInsideItsPeriod() throws Exception {
        long[] member = linkedUser("01077711111", centerA);
        long cu = member[1];
        membershipOf(centerA, cu);
        long product = ptProduct(centerA, 1);
        jdbc.sql("update centers set booking_cancel_policy = 'PREVIOUS_DAY' where id = :id").param("id", centerA).update();
        insert("insert into availabilities (trainer_id, center_id, day, start_time, end_time, repeat_type, slot_minutes, started_on, ended_on, created_at, updated_at) values (" + trainer + ", " + centerA + ", '" + today.plusDays(1).getDayOfWeek().name().substring(0, 3) + "', '10:00', '12:00', 'WEEKLY', 60, '" + today + "', '" + today.plusDays(30) + "', '" + now + "', '" + now + "')");
        var slots = get("/api/trainers/" + trainer + "/availabilities/slots?pt_product_id=" + product).header("Authorization", "Bearer " + jwt.issue(AccountType.USER, member[0], "http://x/")).header("X-Real-IP", "10.9.9." + IP.getAndIncrement()).header("X-Center-Id", String.valueOf(centerA));
        List<Map<String, Object>> days = (List<Map<String, Object>>) call(slots, 200).get("data");
        assertEquals(List.of(), days.get(1).get("slots"));

        String body = "{\"trainer_id\":" + trainer + ",\"pt_product_id\":" + product + ",\"date\":\"" + today.plusDays(1) + "\",\"start_time\":\"10:00\",\"cancel_policy\":\"PREVIOUS_DAY\"}";
        Map<String, Object> refused = call(post("/api/pt-bookings/orders").header("Authorization", "Bearer " + jwt.issue(AccountType.USER, member[0], "http://x/")).header("X-Real-IP", "10.9.9." + IP.getAndIncrement())
                .header("X-Center-Id", String.valueOf(centerA)).contentType("application/json").content(body), 403);
        assertEquals("상품 이용 기간 밖의 날짜입니다.", refused.get("message"));

        long booking = pendingProductBooking(cu, product, today.plusDays(1));
        assertEquals("이용 기간이 지난 뒤의 수업이라 수락할 수 없습니다.", accept(booking, 403).get("message"));
        assertEquals(0L, jdbc.sql("select count(*) from pt_tickets where center_user_id = :c").param("c", cu).query(Long.class).single());

        // 오늘 휴회한 만큼 만료일이 밀려 내일 수업은 기간 안이다
        pause(cu, 0, 0);
        List<Map<String, Object>> after = (List<Map<String, Object>>) call(get("/api/trainers/" + trainer + "/availabilities/slots?pt_product_id=" + product).header("Authorization", "Bearer " + jwt.issue(AccountType.USER, member[0], "http://x/"))
                .header("X-Real-IP", "10.9.9." + IP.getAndIncrement()).header("X-Center-Id", String.valueOf(centerA)), 200).get("data");
        assertFalse(((List<?>) after.get(1).get("slots")).isEmpty(), String.valueOf(after.get(1)));
        accept(booking, 200);
        assertEquals(today.plusDays(1).toString(), expiredOn(jdbc.sql("select id from pt_tickets where center_user_id = :c").param("c", cu).query(Long.class).single()));
    }

    @Test
    void ptSoldAfterAPauseGetsTheBlockedDaysAndReleaseReturnsOnlyWhatIsLeft() throws Exception {
        long[] member = linkedUser("01077712222", centerA);
        long cu = member[1];
        membershipOf(centerA, cu);
        long now5 = pause(cu, 0, 4);
        pause(cu, 10, 12);
        long ticket = ptSale(centerA, cu, ptProduct(centerA, 30));
        assertEquals(today.plusDays(29 + 5 + 3).toString(), expiredOn(ticket));

        // 해제하면 기간 밖이 되는 수업이 있으면 아무것도 바꾸지 않는다
        long late = lesson(centerA, cu, ticket, 1, today.plusDays(36));
        String membershipEnd = jdbc.sql("select cast(ended_on as char) from memberships where center_user_id = :c").param("c", cu).query(String.class).single();
        // 새 만료일과 걸리는 예약의 일시, 항목을 알려 준다
        String held = release(now5);
        assertTrue(held.startsWith("휴회를 끝내기 전에 예약을 확인해 주세요."), held);
        assertTrue(held.contains(today.plusDays(36).getDayOfMonth() + "일(") && held.contains(" 수업 (새 만료일 " + today.plusDays(32).getMonthValue() + "월 " + today.plusDays(32).getDayOfMonth() + "일)"), held);
        assertEquals(today.plusDays(37).toString(), expiredOn(ticket));
        assertEquals(membershipEnd, jdbc.sql("select cast(ended_on as char) from memberships where center_user_id = :c").param("c", cu).query(String.class).single());
        assertEquals(today.plusDays(4).toString(), jdbc.sql("select cast(ended_on as char) from membership_pauses where id = :id").param("id", now5).query(String.class).single());

        jdbc.sql("update lessons set status = 'CANCELED' where id = :id").param("id", late).update();
        assertNull(release(now5));
        assertEquals(today.plusDays(32).toString(), expiredOn(ticket));
    }

    @Test
    void ptSoldAtThePartnerDuringABundlePauseIsStoppedToo() throws Exception {
        long[] member = linkedUser("01077713333", centerA);
        long cuA = member[1];
        call(asOwner(patch("/api/owner/center-users/" + cuA), centerA, saleBody("연동", "01077713333", productBundle, true)), 200);
        long cuB = partnerRow("01077713333");
        long pause = pause(cuA, 0, 4);
        long ticket = ptSale(centerB, cuB, ptProduct(centerB, 30));
        assertEquals(today.plusDays(34).toString(), expiredOn(ticket));
        assertNull(release(pause));
        assertEquals(today.plusDays(29).toString(), expiredOn(ticket));
    }

    @Test
    void aPauseApprovedAfterALaterPtStopsOnlyTheOverlap() throws Exception {
        long[] member = linkedUser("01077714444", centerA);
        long cu = member[1];
        membershipOf(centerA, cu);
        long ticket = ptTicket(centerA, cu);
        jdbc.sql("update pt_tickets set started_on = :s where id = :id").param("s", today.plusDays(2)).param("id", ticket).update();
        long pause = pause(cu, 0, 4);
        assertEquals(today.plusDays(23).toString(), expiredOn(ticket));
        assertNull(release(pause));
        assertEquals(today.plusDays(20).toString(), expiredOn(ticket));
    }

    @Test
    void thePartnerCanPauseDaysOnWhichItsPtWasNotStopped() throws Exception {
        long cuA = sell("01077715555");
        long cuB = partnerRow("01077715555");
        plainMembership(centerB, cuB, today, today.plusDays(1));
        long ticket = ptTicket(centerB, cuB);
        long sold = pause(cuA, 0, 4);
        assertEquals(today.plusDays(23).toString(), expiredOn(ticket));
        assertNull(pauses.rejectedMessage(cuB, today.toString(), today.plusDays(1).toString(), null));
        assertEquals("기간이 겹치는 휴회가 있어요.", pauses.rejectedMessage(cuB, today.toString(), today.plusDays(2).toString(), null));

        // 제휴 지점이 자기 회원권을 휴회한 뒤에 해제해도, 멈췄던 3일을 모두 돌려받는다
        call(asOwner(post("/api/owner/membership-pauses"), centerB, "{\"center_user_id\":" + cuB + ",\"started_on\":\"" + today + "\",\"ended_on\":\"" + today.plusDays(1) + "\"}"), 200);
        assertEquals(today.plusDays(25).toString(), expiredOn(ticket));
        assertNull(release(sold));
        assertEquals(today.plusDays(22).toString(), expiredOn(ticket));
    }

    @Test
    void theTrainerOfAPtWithoutAPeriodHearsAboutTheReleaseAndSeesOneDayTickets() throws Exception {
        long[] member = linkedUser("01077716666", centerA);
        long cu = member[1];
        membershipOf(centerA, cu);
        long ticket = ptTicket(centerA, cu);
        jdbc.sql("update pt_tickets set expired_on = '9999-12-31' where id = :id").param("id", ticket).update();
        lesson(centerA, cu, ticket, 1, today.plusDays(1));
        assertNull(release(pause(cu, 0, 4)));
        assertTrue(notices("trainer", "PAUSE_RELEASED", trainer) > 0);

        // 오늘 끝나는 1일권도 직접 수업 등록에 보인다
        ptProduct(centerA, 1);
        jdbc.sql("update pt_tickets set expired_on = :d where id = :id").param("d", today).param("id", ticket).update();
        insert("insert into trainer_users (trainer_id, center_user_id, source, created_at, updated_at) values (" + trainer + ", " + cu + ", 'TICKET', '" + now + "', '" + now + "')");
        var options = call(get("/api/trainer/users/" + cu + "/direct-lesson").header("Authorization", "Bearer " + jwt.issue(AccountType.TRAINER, trainer, "http://x/")).header("X-Real-IP", "10.9.9." + IP.getAndIncrement()).header("X-Center-Id", String.valueOf(centerA)), 200);
        assertEquals(1, ((List<?>) data(options).get("tickets")).size());
    }

    // ---- 지점 규정 ----

    @Test
    void branchRulesAreSavedAndShownOnTheCenter() throws Exception {
        for (String bad : new String[] {"{}", "{\"multi_pause_rule\":\"FOO\"}", "{\"multi_pause_rule\":1}", "{\"multi_pause_rule\":\"BLOCK\",\"refund_policy\":" + "[1]" + "}",
                "{\"multi_pause_rule\":\"BLOCK\",\"refund_policy\":\"" + "가".repeat(2001) + "\"}"}) {
            call(asOwner(patch("/api/owner/center/branch-rules"), centerA, bad), 422);
        }
        Map<String, Object> saved = data(call(asOwner(patch("/api/owner/center/branch-rules"), centerA, "{\"multi_pause_rule\":\"EXTEND\",\"refund_policy\":\"이용 7일 안에는 전액 환불\"}"), 200));
        assertEquals("EXTEND", saved.get("multi_pause_rule"));
        assertEquals("이용 7일 안에는 전액 환불", saved.get("refund_policy"));
        Map<String, Object> shown = data(call(asOwner(get("/api/owner/center"), centerA, null), 200));
        assertEquals("EXTEND", shown.get("multi_pause_rule"));
        assertEquals("이용 7일 안에는 전액 환불", shown.get("refund_policy"));
        // 한 칸만 보내면 그 칸만 바꾼다
        Map<String, Object> onlyPolicy = data(call(asOwner(patch("/api/owner/center/branch-rules"), centerA, "{\"refund_policy\":\"7일 안 전액 환불\"}"), 200));
        assertEquals("EXTEND", onlyPolicy.get("multi_pause_rule"));
        assertEquals("7일 안 전액 환불", onlyPolicy.get("refund_policy"));
        Map<String, Object> onlyRule = data(call(asOwner(patch("/api/owner/center/branch-rules"), centerA, "{\"multi_pause_rule\":\"EXTEND\"}"), 200));
        assertEquals("7일 안 전액 환불", onlyRule.get("refund_policy"));
        call(asOwner(patch("/api/owner/center/branch-rules"), centerA, "{\"multi_pause_rule\":null}"), 422);
        // 환불 규정을 보내지 않으면 그대로, null 을 보내면 비운다
        assertEquals("7일 안 전액 환불", data(call(asOwner(patch("/api/owner/center/branch-rules"), centerA, "{\"multi_pause_rule\":\"BLOCK\"}"), 200)).get("refund_policy"));
        assertEquals("BLOCK", jdbc.sql("select multi_pause_rule from centers where id = :id").param("id", centerA).query(String.class).single());
        assertNull(data(call(asOwner(patch("/api/owner/center/branch-rules"), centerA, "{\"multi_pause_rule\":\"BLOCK\",\"refund_policy\":null}"), 200)).get("refund_policy"));
        // 다른 지점은 건드리지 않는다
        assertEquals("BLOCK", jdbc.sql("select multi_pause_rule from centers where id = :id").param("id", centerB).query(String.class).single());
        assertFalse(jdbc.sql("select refund_policy from centers where id = :id").param("id", centerA).query().singleRow().get("refund_policy") != null);
    }
}
