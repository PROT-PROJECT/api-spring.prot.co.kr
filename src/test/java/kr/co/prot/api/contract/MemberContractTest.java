package kr.co.prot.api.contract;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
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
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** 회원 계약서: 상품별 조건, 발행, 서명 전 차단, 서명, 조건을 바꿔도 남는 서명본 */
@SpringBootTest
@AutoConfigureMockMvc
class MemberContractTest {

    static final String TAG = "member-contract-test";
    static final AtomicInteger IP = new AtomicInteger(1);
    static final String PNG = drawn(100);
    static final String DOT = drawn(2);

    static String drawn(int width) {
        var image = new java.awt.image.BufferedImage(200, 80, java.awt.image.BufferedImage.TYPE_INT_ARGB);
        var g = image.createGraphics();
        g.setColor(java.awt.Color.BLACK);
        g.fillRect(20, 40, width, 3);
        g.dispose();
        var out = new java.io.ByteArrayOutputStream();
        try {
            javax.imageio.ImageIO.write(image, "png", out);
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        return "data:image/png;base64," + java.util.Base64.getEncoder().encodeToString(out.toByteArray());
    }

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @Autowired JwtIssuer jwt;
    @Autowired Contracts contracts;

    long owner, center, user, centerUser, otherUser, admin, product, template;
    final String now = LocalDateTime.now().withNano(0).toString().replace('T', ' ');

    static List<Long> ids(String json, String path) {
        return com.jayway.jsonpath.JsonPath.<List<Number>>read(json, path).stream().map(Number::longValue).toList();
    }

    long insert(String sql) {
        jdbc.sql(sql).update();
        return jdbc.sql("select last_insert_id()").query(Long.class).single();
    }

    long count(String sql) {
        return jdbc.sql(sql).query(Long.class).single();
    }

    @BeforeEach
    void seed() {
        String suffix = String.format("%04d", ThreadLocalRandom.current().nextInt(10000));
        owner = insert("insert into owners (name, contact, email, password) values ('시험대표', '010" + suffix + "1111', '" + TAG + suffix + "@x.kr', 'x')");
        String code;
        do {
            code = "K" + String.format("%04d", ThreadLocalRandom.current().nextInt(10000));
        } while (count("select count(*) from centers where code = '" + code + "'") > 0);
        center = insert("insert into centers (owner_id, name, code, business_number, address, contact) values (" + owner + ", '시험지점', '" + code + "', '7777777777', '서울', '020000000')");
        jdbc.sql("update owners set center_id = :c where id = :o").param("c", center).param("o", owner).update();
        jdbc.sql("insert into center_subscriptions (center_id, customer_key, is_exempt, status) values (:c, :k, 1, 'PENDING')").param("c", center).param("k", TAG + System.nanoTime()).update();
        user = insert("insert into users (name, contact, center_id, created_at, updated_at) values ('" + TAG + "', '010" + suffix + "2222', " + center + ", '" + now + "', '" + now + "')");
        otherUser = insert("insert into users (name, contact, center_id, created_at, updated_at) values ('" + TAG + "', '010" + suffix + "3333', " + center + ", '" + now + "', '" + now + "')");
        centerUser = insert("insert into center_users (center_id, user_id, name, contact, joined_on, linked_at, created_at, updated_at) values (" + center + ", " + user + ", '시험회원', '010" + suffix + "2222', '2026-01-01', '" + now + "', '" + now + "', '" + now + "')");
        admin = insert("insert into admins (name, email, password, created_at, updated_at) values ('" + TAG + "', '" + TAG + suffix + "@admin.kr', 'x', '" + now + "', '" + now + "')");
        product = insert("insert into membership_products (center_id, name, months, price, created_at, updated_at) values (" + center + ", '시험 1개월', 1, 10000, '" + now + "', '" + now + "')");
    }

    @AfterEach
    void clean() {
        for (String t : List.of("member_contracts", "product_contracts", "check_ins", "payments", "pt_booking_orders", "lessons", "pt_bookings", "pt_tickets", "pt_products", "center_trainers", "memberships", "membership_products", "center_users", "center_subscriptions")) {
            jdbc.sql("delete from " + t + " where center_id = :c").param("c", center).update();
        }
        jdbc.sql("delete from trainer_users where center_user_id = :cu").param("cu", centerUser).update();
        jdbc.sql("delete from trainers where name = :n").param("n", TAG).update();
        jdbc.sql("delete from xp_histories where user_id = :u").param("u", user).update();
        jdbc.sql("delete from contract_templates where admin_id = :a").param("a", admin).update();
        jdbc.sql("delete from admins where id = :a").param("a", admin).update();
        jdbc.sql("delete from users where id in (:u, :o)").param("u", user).param("o", otherUser).update();
        jdbc.sql("update owners set center_id = null where id = :o").param("o", owner).update();
        jdbc.sql("delete from centers where id = :c").param("c", center).update();
        jdbc.sql("delete from owners where id = :o").param("o", owner).update();
    }

    MockHttpServletResponse call(MockHttpServletRequestBuilder request, AccountType type, long id, String body) throws Exception {
        request.header("Authorization", "Bearer " + jwt.issue(type, id, "http://x/")).header("X-Center-Id", center).header("X-Real-IP", "10.8.7." + IP.getAndIncrement());
        if (body != null) {
            request.contentType("application/json").content(body);
        }
        return mvc.perform(request).andReturn().getResponse();
    }

    static String text(MockHttpServletResponse r) throws Exception {
        return r.getContentAsString(StandardCharsets.UTF_8);
    }

    String connect(String term) throws Exception {
        return text(call(post("/api/owner/product-contracts"), AccountType.OWNER, owner,
                "{\"product_type\":\"MEMBERSHIP\",\"product_id\":" + product + ",\"template_id\":" + template + ",\"is_required\":true,\"terms\":{\"시험칸\":\"" + term + "\"}}"));
    }

    String checkIn() throws Exception {
        return text(call(post("/api/check-ins"), AccountType.USER, user, "{\"method\":\"QR\",\"check_in_code\":\"" + code() + "\"}"));
    }

    String code() {
        jdbc.sql("update centers set check_in_code = :k where id = :c").param("k", "T" + center).param("c", center).update();
        return "T" + center;
    }

    @Test
    void unsignedRequiredContractBlocksUntilSignedAndStaysAfterTermsChange() throws Exception {
        String created = text(call(post("/api/admin/contract-templates"), AccountType.ADMIN, admin,
                "{\"type\":\"MEMBERSHIP\",\"version\":\"t" + admin + "\",\"title\":\"시험 양식\",\"body\":\"{{회원명}} {{상품명}} {{계약총액}}원 {{시험칸}} {{금액}}원 {{판매자}} {{지점전화}}\"}"));
        assertTrue(created.contains("시험칸"), created);
        template = count("select max(id) from contract_templates where admin_id = " + admin);

        // 조건을 정하기 전에 산 이용권은 계약서가 없어 막히지 않는다
        long legacy = insert("insert into memberships (center_id, center_user_id, membership_product_id, name, months, price, started_on, ended_on, created_at, updated_at) values (" + center + ", " + centerUser + ", " + product + ", '예전권', 1, 0, '"
                + LocalDate.now() + "', '" + LocalDate.now() + "', '" + now + "', '" + now + "')");
        String missing = connect("");
        assertTrue(missing.contains("빈칸을 모두 적어 주세요: 시험칸"), missing);
        String saved = connect("처음 조건");
        assertTrue(saved.contains("처음 조건"), saved);
        String first = checkIn();
        assertTrue(first.contains("\"success\":true"), first);
        jdbc.sql("delete from check_ins where center_id = :c").param("c", center).update();
        jdbc.sql("delete from memberships where id = :id").param("id", legacy).update();

        // 자동 칸이 되기 전에 대표가 적어 저장한 금액, 판매자
        jdbc.sql("update product_contracts set terms = :t where center_id = :c").param("t", "{\"시험칸\":\"처음 조건\",\"금액\":\"1\",\"판매자\":\"남\"}").param("c", center).update();
        MockHttpServletResponse sold = call(post("/api/owner/center-users/" + centerUser), AccountType.OWNER, owner,
                "{\"_method\":\"patch\",\"name\":\"시험회원\",\"contact\":\"" + jdbc.sql("select contact from center_users where id = :id").param("id", centerUser).query(String.class).single()
                        + "\",\"membership_product_id\":" + product + ",\"method\":\"CASH\"}");
        assertEquals(200, sold.getStatus(), text(sold));
        long contract = count("select id from member_contracts where center_id = " + center);
        String body = jdbc.sql("select body from member_contracts where id = :id").param("id", contract).query(String.class).single();
        // 예전에 적어 둔 금액, 판매자 값보다 실제 판매 값이 쓰인다
        assertEquals("시험회원 시험 1개월 10,000원 처음 조건 10,000원 시험지점 02-000-0000", body);
        String unsignedFlag = "\"unsigned_contract_id\":" + contract;
        String membership = text(call(get("/api/memberships/current"), AccountType.USER, user, null));
        assertTrue(membership.contains(unsignedFlag), membership);
        long sale = count("select membership_id from member_contracts where id = " + contract);
        assertEquals(contract, contracts.unsignedMembershipContract(-1, sale));
        String blocked = checkIn();
        assertTrue(blocked.contains(Contracts.SIGN_FIRST), blocked);

        assertEquals(404, call(get("/api/member-contracts/" + contract), AccountType.USER, otherUser, null).getStatus());
        String shown = text(call(get("/api/member-contracts/" + contract), AccountType.USER, user, null));
        assertTrue(shown.contains("처음 조건") && shown.contains("\"signed_at\":null"), shown);
        String hash = jdbc.sql("select document_hash from member_contracts where id = :id").param("id", contract).query(String.class).single();
        String wrong = text(call(post("/api/member-contracts/" + contract + "/sign"), AccountType.USER, user, "{\"document_hash\":\"x\",\"is_adult\":true,\"signature\":\"" + PNG + "\"}"));
        assertTrue(wrong.contains("계약서를 다시 열어"), wrong);
        for (String bad : List.of("data:image/png;base64,iVBORw0KGgoAAAANSUhEUg==", DOT)) {
            String refused = text(call(post("/api/member-contracts/" + contract + "/sign"), AccountType.USER, user, "{\"document_hash\":\"" + hash + "\",\"is_adult\":true,\"signature\":\"" + bad + "\"}"));
            assertTrue(refused.contains("서명을 다시 해 주세요"), refused);
        }
        String signed = text(call(post("/api/member-contracts/" + contract + "/sign"), AccountType.USER, user, "{\"document_hash\":\"" + hash + "\",\"is_adult\":true,\"signature\":\"" + PNG + "\"}"));
        assertTrue(signed.contains("\"sign_method\":\"APP\""), signed);
        String cleared = text(call(get("/api/memberships/current"), AccountType.USER, user, null));
        assertTrue(!cleared.contains("unsigned_contract_id"), cleared);
        String entered = checkIn();
        assertTrue(entered.contains("\"success\":true"), entered);

        connect("바뀐 조건");
        String after = text(call(get("/api/owner/member-contracts/" + contract), AccountType.OWNER, owner, null));
        assertTrue(after.contains("처음 조건") && !after.contains("바뀐 조건") && after.contains(PNG), after);
    }

    @Test
    void paidBookingContractKeepsPaidAmountAndUnsignedLessonCannotBeCompleted() throws Exception {
        text(call(post("/api/admin/contract-templates"), AccountType.ADMIN, admin,
                "{\"type\":\"PT\",\"version\":\"p" + admin + "\",\"title\":\"" + "긴".repeat(100) + "\",\"body\":\"{{실납부액}}원 {{결제수단}}\"}"));
        long ptTemplate = count("select max(id) from contract_templates where admin_id = " + admin);
        long trainer = insert("insert into trainers (name, trainer_code, center_id) values ('" + TAG + "', '" + String.format("%05d", ThreadLocalRandom.current().nextInt(100000)) + "', " + center + ")");
        jdbc.sql("insert into center_trainers (center_id, trainer_id, status, joined_on) values (:c, :t, 'ACTIVE', '2026-01-01')").param("c", center).param("t", trainer).update();
        long pt = insert("insert into pt_products (center_id, trainer_id, type, name, lesson_count, lesson_minutes, price, valid_months, `order`) values (" + center + ", " + trainer + ", 'NORMAL', '시험 PT', 10, 50, 100000, 3, 1)");
        String connected = text(call(post("/api/owner/product-contracts"), AccountType.OWNER, owner,
                "{\"product_type\":\"PT\",\"product_id\":" + pt + ",\"template_id\":" + ptTemplate + ",\"is_required\":true}"));
        assertTrue(connected.contains("\"success\":true"), connected);
        LocalDate day = LocalDate.now(Dates.SEOUL).plusDays(1);
        long booking = insert("insert into pt_bookings (center_id, center_user_id, trainer_id, pt_product_id, product_name, lesson_minutes, scheduled_started_at, scheduled_ended_at, status, created_at, updated_at) values (" + center + ", " + centerUser + ", " + trainer + ", " + pt
                + ", '시험 PT', 50, '" + day + " 10:00:00', '" + day + " 10:50:00', 'PENDING', '" + now + "', '" + now + "')");
        jdbc.sql("insert into pt_booking_orders (order_id, center_id, center_user_id, trainer_id, pt_product_id, pt_booking_id, order_name, amount, lesson_count, lesson_minutes, valid_months, date, start_time, created_at, updated_at) values (:o, :c, :cu, :t, :p, :b, '시험 PT', 90000, 10, 50, 3, :d, '10:00', :at, :at)")
                // 주문 시각은 앱과 같은 서울 시각이어야 한다 (DB 의 now() 는 CI 에서 UTC 라 조건 연결보다 앞선다)
                .param("at", LocalDateTime.now(Dates.SEOUL).withNano(0)).param("o", TAG + booking).param("c", center).param("cu", centerUser).param("t", trainer).param("p", pt).param("b", booking).param("d", day).update();
        jdbc.sql("insert into payments (center_id, center_user_id, pt_booking_id, product_name, amount, method, status, paid_at) values (:c, :cu, :b, '시험 PT', 90000, 'TOSS', 'PAID', now())")
                .param("c", center).param("cu", centerUser).param("b", booking).update();

        String accepted = text(call(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch("/api/trainer/pt-bookings/" + booking + "/accept"), AccountType.TRAINER, trainer, "{}"));
        assertTrue(accepted.contains("\"success\":true"), accepted);
        assertEquals("90,000원 토스", jdbc.sql("select body from member_contracts where center_id = :c").param("c", center).query(String.class).single());

        long ticket = count("select id from pt_tickets where center_id = " + center);
        jdbc.sql("update pt_tickets set started_on = :d where id = :id").param("d", LocalDate.now(Dates.SEOUL)).param("id", ticket).update();
        long contract = count("select id from member_contracts where center_id = " + center);
        String options = text(call(get("/api/trainers/" + trainer + "/booking-options"), AccountType.USER, user, null));
        assertEquals(List.of(), ids(options, "$.data.pt_tickets[*].id"));
        assertEquals(List.of(ticket), ids(options, "$.data.unsigned_tickets[*].id"));
        assertEquals(List.of(contract), ids(options, "$.data.unsigned_tickets[*].contract_id"));
        String current = text(call(get("/api/pt-tickets/current"), AccountType.USER, user, null));
        assertTrue(current.contains("\"unsigned_contract_id\":" + contract), current);
        String direct = text(call(get("/api/trainer/users/" + centerUser + "/direct-lesson"), AccountType.TRAINER, trainer, null));
        assertTrue(direct.contains("\"is_unsigned\":1"), direct);
        jdbc.sql("update member_contracts set signed_at = :at where id = :id").param("at", now).param("id", contract).update();
        String usable = text(call(get("/api/trainers/" + trainer + "/booking-options"), AccountType.USER, user, null));
        assertEquals(List.of(ticket), ids(usable, "$.data.pt_tickets[*].id"));
        assertTrue(!usable.contains("unsigned_tickets"), usable);
        jdbc.sql("update member_contracts set signed_at = null where id = :id").param("id", contract).update();

        long lesson = count("select id from lessons where pt_booking_id = " + booking);
        jdbc.sql("update lessons set scheduled_started_at = now() - interval 2 hour, scheduled_ended_at = now() - interval 1 hour where id = :id").param("id", lesson).update();
        String refused = text(call(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch("/api/trainer/lesson-records/" + lesson + "/confirm"), AccountType.TRAINER, trainer, "{\"started_at\":\"00:00\",\"ended_at\":\"00:01\"}"));
        assertTrue(refused.contains("서명한 뒤 작성"), refused);
    }
}
