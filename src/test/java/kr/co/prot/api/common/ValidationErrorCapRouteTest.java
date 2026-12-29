package kr.co.prot.api.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.concurrent.atomic.AtomicInteger;
import kr.co.prot.api.auth.AccountType;
import kr.co.prot.api.auth.JwtIssuer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.json.JsonMapper;

/** 실제 라우트(쿠폰 만들기)에 항목마다 오류가 나는 큰 배열을 보내도 응답이 작고, 한도를 넘는 배열은 읽기 전에 422 로 막힌다 */
@SpringBootTest
@AutoConfigureMockMvc
class ValidationErrorCapRouteTest {

    static final AtomicInteger IP = new AtomicInteger(1);
    static final String TAG = "err-cap-test";
    static final JsonMapper JSON = JsonMapper.builder().build();

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @Autowired JwtIssuer jwt;

    long owner;
    long center;

    long insert(String sql) {
        jdbc.sql(sql).update();
        return jdbc.sql("select last_insert_id()").query(Long.class).single();
    }

    @BeforeEach
    void seed() {
        clean();
        String t = LocalDateTime.now().withNano(0).toString().replace('T', ' ');
        owner = insert("insert into owners (contact, email, name, password, created_at, updated_at) values ('0100000" + (int) (Math.random() * 9000 + 1000) + "', '" + TAG + System.nanoTime() + "@t.kr', '" + TAG + "', 'x', '" + t + "', '" + t + "')");
        center = insert("insert into centers (address, business_number, code, name, owner_id, created_at, updated_at) values ('주소', '1', 'E" + (int) (Math.random() * 9000 + 1000) + "', '" + TAG + "', " + owner + ", '" + t + "', '" + t + "')");
        insert("insert into center_subscriptions (center_id, is_exempt, status, customer_key, created_at, updated_at) values (" + center + ", 0, 'ACTIVE', '" + TAG + System.nanoTime() + "', '" + t + "', '" + t + "')");
        jdbc.sql("update owners set center_id = " + center + " where id = " + owner).update();
    }

    @AfterEach
    void clean() {
        jdbc.sql("delete from center_subscriptions where center_id in (select id from centers where name = '" + TAG + "')").update();
        jdbc.sql("update owners set center_id = null where name = '" + TAG + "'").update();
        jdbc.sql("delete from centers where name = '" + TAG + "'").update();
        jdbc.sql("delete from owners where name = '" + TAG + "'").update();
    }

    org.springframework.mock.web.MockHttpServletResponse coupon(int ids) throws Exception {
        StringBuilder sb = new StringBuilder("{\"name\":\"쿠폰\",\"required_point\":100,\"discount_amount\":100,\"target\":\"PRODUCT\",\"valid_days\":30,\"pt_product_ids\":[");
        for (int i = 0; i < ids; i++) {
            sb.append(i == 0 ? "" : ",").append("\"x").append(i).append('"');
        }
        sb.append("]}");
        return mvc.perform(post("/api/owner/coupons").header("Authorization", "Bearer " + jwt.issue(AccountType.OWNER, owner, "http://x/")).header("X-Real-IP", "10.9.9." + IP.getAndIncrement())
                .contentType(MediaType.APPLICATION_JSON).content(sb.toString())).andReturn().getResponse();
    }

    @Test
    void bigArrayGetsSmallResponseWithFirstErrorAndCount() throws Exception {
        var res = coupon(9000);
        String body = res.getContentAsString(StandardCharsets.UTF_8);
        assertEquals(422, res.getStatus());
        assertTrue(body.length() < 60_000, "응답이 " + body.length() + "자");
        var json = JSON.readTree(body);
        assertTrue(json.get("errors").size() <= Rules.MAX_ERROR_FIELDS);
        assertTrue(json.get("message").asString().startsWith("pt_product_ids.0"), json.get("message").asString());
        // 항목 오류 9000건(+ 다른 칸 오류가 있으면 그만큼 더)에서 첫 건을 뺀 수가 "(외 N건)" 에 그대로 들어간다
        var m = java.util.regex.Pattern.compile(" \\(외 (\\d+)건\\)$").matcher(json.get("message").asString());
        assertTrue(m.find() && Integer.parseInt(m.group(1)) >= 8999, json.get("message").asString());
        assertEquals(1, json.get("errors").get("pt_product_ids.0").size());
    }

    @Test
    void arrayOverTheItemLimitIsRefusedAtTheDoor() throws Exception {
        var res = coupon(kr.co.prot.api.config.RequestNormalizeFilter.MAX_JSON_ITEMS + 1);
        assertEquals(422, res.getStatus());
        String body = res.getContentAsString(StandardCharsets.UTF_8);
        assertTrue(body.length() < 500, body);
        assertTrue(body.contains("요청 항목이 너무 많습니다."));
    }
}
