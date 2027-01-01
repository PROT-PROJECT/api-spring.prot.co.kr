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
    static final String PNG = "data:image/png;base64,iVBORw0KGgoAAAANSUhEUg==";

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @Autowired JwtIssuer jwt;

    long owner, center, user, centerUser, otherUser, admin, product, template;
    final String now = LocalDateTime.now().withNano(0).toString().replace('T', ' ');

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
        for (String t : List.of("member_contracts", "product_contracts", "check_ins", "payments", "memberships", "membership_products", "center_users", "center_subscriptions")) {
            jdbc.sql("delete from " + t + " where center_id = :c").param("c", center).update();
        }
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
                "{\"type\":\"MEMBERSHIP\",\"version\":\"t" + admin + "\",\"title\":\"시험 양식\",\"body\":\"{{회원명}} {{상품명}} {{계약총액}}원 {{시험칸}}\"}"));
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

        MockHttpServletResponse sold = call(post("/api/owner/center-users/" + centerUser), AccountType.OWNER, owner,
                "{\"_method\":\"patch\",\"name\":\"시험회원\",\"contact\":\"" + jdbc.sql("select contact from center_users where id = :id").param("id", centerUser).query(String.class).single()
                        + "\",\"membership_product_id\":" + product + ",\"method\":\"CASH\"}");
        assertEquals(200, sold.getStatus(), text(sold));
        long contract = count("select id from member_contracts where center_id = " + center);
        String body = jdbc.sql("select body from member_contracts where id = :id").param("id", contract).query(String.class).single();
        assertEquals("시험회원 시험 1개월 10,000원 처음 조건", body);
        String blocked = checkIn();
        assertTrue(blocked.contains(Contracts.SIGN_FIRST), blocked);

        assertEquals(404, call(get("/api/member-contracts/" + contract), AccountType.USER, otherUser, null).getStatus());
        String shown = text(call(get("/api/member-contracts/" + contract), AccountType.USER, user, null));
        assertTrue(shown.contains("처음 조건") && shown.contains("\"signed_at\":null"), shown);
        String hash = jdbc.sql("select document_hash from member_contracts where id = :id").param("id", contract).query(String.class).single();
        String wrong = text(call(post("/api/member-contracts/" + contract + "/sign"), AccountType.USER, user, "{\"document_hash\":\"x\",\"is_adult\":true,\"signature\":\"" + PNG + "\"}"));
        assertTrue(wrong.contains("계약서를 다시 열어"), wrong);
        String signed = text(call(post("/api/member-contracts/" + contract + "/sign"), AccountType.USER, user, "{\"document_hash\":\"" + hash + "\",\"is_adult\":true,\"signature\":\"" + PNG + "\"}"));
        assertTrue(signed.contains("\"sign_method\":\"APP\""), signed);
        String entered = checkIn();
        assertTrue(entered.contains("\"success\":true"), entered);

        connect("바뀐 조건");
        String after = text(call(get("/api/owner/member-contracts/" + contract), AccountType.OWNER, owner, null));
        assertTrue(after.contains("처음 조건") && !after.contains("바뀐 조건") && after.contains(PNG), after);
    }
}
