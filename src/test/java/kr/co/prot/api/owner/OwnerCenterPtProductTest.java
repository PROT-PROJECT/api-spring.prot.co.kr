package kr.co.prot.api.owner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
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

/** 센터 공통 PT 상품과 이벤트 */
@SpringBootTest
@AutoConfigureMockMvc
class OwnerCenterPtProductTest {

    static final String TAG = "center-pt-test";
    static final AtomicInteger IP = new AtomicInteger(1);

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @Autowired JwtIssuer jwt;

    long owner, center, otherOwner, otherCenter;
    final LocalDate today = LocalDate.now();

    long insert(String sql) {
        jdbc.sql(sql).update();
        return jdbc.sql("select last_insert_id()").query(Long.class).single();
    }

    long center(long ownerId, String businessNumber) {
        String code;
        do {
            code = "V" + String.format("%04d", java.util.concurrent.ThreadLocalRandom.current().nextInt(10000));
        } while (jdbc.sql("select count(*) from centers where code = :c").param("c", code).query(Long.class).single() > 0);
        long id = insert("insert into centers (owner_id, name, code, business_number, address) values (" + ownerId + ", '" + TAG + "', '" + code + "', '" + businessNumber + "', '서울')");
        jdbc.sql("insert into center_subscriptions (center_id, customer_key, is_exempt, status) values (:c, :k, 1, 'PENDING')").param("c", id).param("k", TAG + System.nanoTime()).update();
        return id;
    }

    @BeforeEach
    void seed() {
        owner = insert("insert into owners (name, contact, email, password) values ('" + TAG + "', '01000006661', '" + TAG + "1@x.kr', 'x')");
        center = center(owner, "6666666661");
        otherOwner = insert("insert into owners (name, contact, email, password) values ('" + TAG + "', '01000006662', '" + TAG + "2@x.kr', 'x')");
        otherCenter = center(otherOwner, "6666666662");
    }

    @AfterEach
    void clean() {
        for (String t : List.of("center_pt_products", "center_subscriptions")) {
            jdbc.sql("delete from " + t + " where center_id in (:c)").param("c", List.of(center, otherCenter)).update();
        }
        jdbc.sql("delete from centers where id in (:c)").param("c", List.of(center, otherCenter)).update();
        jdbc.sql("delete from owners where id in (:o)").param("o", List.of(owner, otherOwner)).update();
    }

    MockHttpServletResponse call(MockHttpServletRequestBuilder b, long ownerId, long centerId, String body) throws Exception {
        b.header("X-Center-Id", centerId).header("Authorization", "Bearer " + jwt.issue(AccountType.OWNER, ownerId, "http://x/")).header("X-Real-IP", "10.9.4." + IP.getAndIncrement());
        return mvc.perform(body == null ? b : b.contentType("application/json").content(body)).andReturn().getResponse();
    }

    MockHttpServletResponse mine(MockHttpServletRequestBuilder b, String body) throws Exception {
        return call(b, owner, center, body);
    }

    static String text(MockHttpServletResponse r) throws Exception {
        return r.getContentAsString(StandardCharsets.UTF_8);
    }

    long create(String body) throws Exception {
        MockHttpServletResponse r = mine(post("/api/owner/center-pt-products"), body);
        assertEquals(200, r.getStatus(), text(r));
        return jdbc.sql("select max(id) from center_pt_products where center_id = :c").param("c", center).query(Long.class).single();
    }

    static String product(String name, String extra) {
        return "{\"name\":\"" + name + "\",\"valid_months\":3,\"lesson_count\":20,\"unit_price\":55000" + extra + "}";
    }

    @Test
    void createsAListsAndShowsThePriceFromTheUnitPrice() throws Exception {
        MockHttpServletResponse r = mine(post("/api/owner/center-pt-products"), product("공통 PT 20회권", ""));
        assertEquals(200, r.getStatus(), text(r));
        String body = text(r);
        assertTrue(body.contains("\"price\":1100000") && body.contains("\"sale_price\":1100000") && body.contains("\"sale_lesson_count\":20") && body.contains("\"event\":null") && body.contains("\"is_visible\":1"), body);
        // 다른 센터에는 보이지 않는다
        assertTrue(!text(call(get("/api/owner/center-pt-products"), otherOwner, otherCenter, null)).contains("공통 PT 20회권"));
        assertTrue(text(mine(get("/api/owner/center-pt-products"), null)).contains("공통 PT 20회권"));
    }

    @Test
    void keepsTheLessonMinutes() throws Exception {
        long id = create(product("50분", ",\"lesson_minutes\":50"));
        assertTrue(text(mine(get("/api/owner/center-pt-products"), null)).contains("\"lesson_minutes\":50"));
        // 안 보내면 그대로, 보내면 바뀐다 (이벤트를 보내는 저장도 같다)
        assertTrue(text(mine(patch("/api/owner/center-pt-products/" + id), product("50분", ""))).contains("\"lesson_minutes\":50"));
        assertTrue(text(mine(patch("/api/owner/center-pt-products/" + id), product("30분", ",\"lesson_minutes\":30,\"event_enabled\":0"))).contains("\"lesson_minutes\":30"));
        assertEquals(422, mine(patch("/api/owner/center-pt-products/" + id), product("30분", ",\"lesson_minutes\":0")).getStatus());
    }

    @Test
    void refusesBadInput() throws Exception {
        for (String bad : List.of("{}", product("", ""), "{\"name\":\"a\",\"valid_months\":3,\"lesson_count\":0,\"unit_price\":1000}", "{\"name\":\"a\",\"valid_months\":0,\"lesson_count\":1,\"unit_price\":1000}",
                "{\"name\":\"a\",\"valid_months\":3,\"lesson_count\":1,\"unit_price\":\"x\"}", "{\"name\":\"a\",\"valid_months\":3,\"lesson_count\":1,\"unit_price\":-5}")) {
            MockHttpServletResponse r = mine(post("/api/owner/center-pt-products"), bad);
            assertEquals(422, r.getStatus(), bad + " " + text(r));
        }
        assertEquals(0, jdbc.sql("select count(*) from center_pt_products where center_id = :c").param("c", center).query(Long.class).single());
    }

    @Test
    void eventNeedsItsConditions() throws Exception {
        String start = today.minusDays(1).toString();
        String end = today.plusDays(10).toString();
        for (String bad : List.of(",\"event_enabled\":1", ",\"event_enabled\":1,\"event_started_on\":\"" + start + "\",\"event_ended_on\":\"" + end + "\"",
                ",\"event_enabled\":1,\"event_started_on\":\"" + end + "\",\"event_ended_on\":\"" + start + "\",\"bonus_count\":2", ",\"event_enabled\":1,\"event_started_on\":\"" + start + "\",\"event_ended_on\":\"" + end + "\",\"bonus_count\":0")) {
            MockHttpServletResponse r = mine(post("/api/owner/center-pt-products"), product("이벤트", bad));
            assertEquals(422, r.getStatus(), bad + " " + text(r));
        }
        MockHttpServletResponse r = mine(post("/api/owner/center-pt-products"), product("이벤트", ",\"event_enabled\":1,\"event_started_on\":\"" + start + "\",\"event_ended_on\":\"" + end + "\",\"bonus_count\":2"));
        assertEquals(200, r.getStatus(), text(r));
        // 진행 중인 이벤트: 추가 횟수는 덤이라 금액은 그대로이고 판매 횟수만 기본 + 추가
        assertTrue(text(r).contains("\"status\":\"ACTIVE\"") && text(r).contains("\"sale_lesson_count\":22") && text(r).contains("\"sale_price\":1100000") && text(r).contains("\"total_price\":1100000") && text(r).contains("\"total_lesson_count\":22"), text(r));
    }

    @Test
    void eventStatusFollowsTheDates() throws Exception {
        long future = create(product("예정", ",\"event_enabled\":1,\"event_started_on\":\"" + today.plusDays(5) + "\",\"event_ended_on\":\"" + today.plusDays(9) + "\",\"bonus_count\":2"));
        long past = create(product("종료", ",\"event_enabled\":1,\"event_started_on\":\"" + today.minusDays(9) + "\",\"event_ended_on\":\"" + today.minusDays(5) + "\",\"bonus_count\":2"));
        String body = text(mine(get("/api/owner/center-pt-products"), null));
        assertTrue(body.contains("\"status\":\"SCHEDULED\"") && body.contains("\"status\":\"ENDED\""), body);
        // 예정, 종료된 이벤트는 판매 횟수를 늘리지 않는다
        assertTrue(!body.contains("\"sale_lesson_count\":22"), body);
        assertEquals(403, mine(post("/api/owner/center-pt-products/" + past + "/end-event"), null).getStatus());
        MockHttpServletResponse r = mine(post("/api/owner/center-pt-products/" + future + "/end-event"), null);
        assertEquals(200, r.getStatus(), text(r));
        assertTrue(text(r).contains("\"event\":null"), text(r));
    }

    @Test
    void endingARunningEventStopsItYesterdayAndAUpdateKeepsOrClearsIt() throws Exception {
        long id = create(product("진행", ",\"event_enabled\":1,\"event_started_on\":\"" + today.minusDays(3) + "\",\"event_ended_on\":\"" + today.plusDays(9) + "\",\"bonus_count\":2"));
        MockHttpServletResponse r = mine(post("/api/owner/center-pt-products/" + id + "/end-event"), null);
        assertEquals(200, r.getStatus(), text(r));
        assertTrue(text(r).contains("\"status\":\"ENDED\"") && text(r).contains("\"ended_on\":\"" + today.minusDays(1) + "\"") && text(r).contains("\"sale_lesson_count\":20"), text(r));
        // event_enabled 를 안 보내면 이벤트는 그대로, 0 이면 지운다
        r = mine(patch("/api/owner/center-pt-products/" + id), product("진행 수정", ""));
        assertEquals(200, r.getStatus(), text(r));
        assertTrue(text(r).contains("진행 수정") && text(r).contains("\"status\":\"ENDED\""), text(r));
        r = mine(patch("/api/owner/center-pt-products/" + id), product("진행 수정", ",\"event_enabled\":0"));
        assertTrue(text(r).contains("\"event\":null"), text(r));
        // 오늘 시작한 이벤트를 끝내면 이벤트를 지운다
        long todayStart = create(product("오늘", ",\"event_enabled\":1,\"event_started_on\":\"" + today + "\",\"event_ended_on\":\"" + today.plusDays(9) + "\",\"bonus_count\":2"));
        assertTrue(text(mine(post("/api/owner/center-pt-products/" + todayStart + "/end-event"), null)).contains("\"event\":null"));
        assertEquals(403, mine(post("/api/owner/center-pt-products/" + todayStart + "/end-event"), null).getStatus());
    }

    @Test
    void visibilityAndDeleteAreScopedToTheCenter() throws Exception {
        long id = create(product("숨길 것", ""));
        MockHttpServletResponse r = mine(patch("/api/owner/center-pt-products/" + id + "/visibility"), "{\"is_visible\":0}");
        assertEquals(200, r.getStatus(), text(r));
        assertTrue(text(r).contains("\"is_visible\":0"), text(r));
        assertEquals(422, mine(patch("/api/owner/center-pt-products/" + id + "/visibility"), "{}").getStatus());
        // 다른 센터 대표는 고치거나 지울 수 없다
        assertEquals(403, call(patch("/api/owner/center-pt-products/" + id + "/visibility"), otherOwner, otherCenter, "{\"is_visible\":1}").getStatus());
        assertEquals(403, call(delete("/api/owner/center-pt-products/" + id), otherOwner, otherCenter, null).getStatus());
        assertEquals(403, call(patch("/api/owner/center-pt-products/" + id), otherOwner, otherCenter, product("남의 것", "")).getStatus());
        assertEquals(200, mine(delete("/api/owner/center-pt-products/" + id), null).getStatus());
        assertTrue(!text(mine(get("/api/owner/center-pt-products"), null)).contains("숨길 것"));
        assertEquals(404, mine(delete("/api/owner/center-pt-products/" + id), null).getStatus());
        assertEquals(404, mine(patch("/api/owner/center-pt-products/99999999"), product("x", "")).getStatus());
        assertEquals(1, jdbc.sql("select count(*) from center_pt_products where id = :id and deleted_at is not null").param("id", id).query(Long.class).single());
    }

    @Test
    void eventDatesMustBeExactlyYearMonthDay() throws Exception {
        String ok = "\"event_enabled\":1,\"bonus_count\":2,";
        for (String[] bad : new String[][] {{"2027-01-02", "2027-01-01T24:00:00"}, {"2027-01-02T00:00:00", "2027-01-09"}, {"2027-1-2", "2027-01-09"}, {"2027-01-02", "2027-02-30"}}) {
            String extra = "," + ok + "\"event_started_on\":\"" + bad[0] + "\",\"event_ended_on\":\"" + bad[1] + "\"";
            assertEquals(422, mine(post("/api/owner/center-pt-products"), product("날짜", extra)).getStatus(), extra);
            long id = create(product("날짜 수정", ""));
            assertEquals(422, mine(patch("/api/owner/center-pt-products/" + id), product("날짜 수정", extra)).getStatus(), extra);
        }
        // 형식이 맞으면 보낸 값 그대로 저장한다
        MockHttpServletResponse r = mine(post("/api/owner/center-pt-products"), product("날짜", "," + ok + "\"event_started_on\":\"2027-01-02\",\"event_ended_on\":\"2027-01-09\""));
        assertEquals(200, r.getStatus(), text(r));
        assertTrue(text(r).contains("\"started_on\":\"2027-01-02\"") && text(r).contains("\"ended_on\":\"2027-01-09\""), text(r));
    }

    @Test
    void parallelCreatesEachGetTheirOwnProductBack() throws Exception {
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(6);
        try {
            List<java.util.concurrent.Future<String>> results = new java.util.ArrayList<>();
            for (int i = 0; i < 6; i++) {
                String name = "동시" + i;
                results.add(pool.submit(() -> name + "|" + text(mine(post("/api/owner/center-pt-products"), product(name, "")))));
            }
            java.util.Set<String> ids = new java.util.HashSet<>();
            for (java.util.concurrent.Future<String> f : results) {
                String[] parts = f.get().split("\\|", 2);
                assertTrue(parts[1].contains("\"name\":\"" + parts[0] + "\""), parts[1]);
                java.util.regex.Matcher m = java.util.regex.Pattern.compile("\"data\":\\{\"id\":(\\d+)").matcher(parts[1]);
                assertTrue(m.find(), parts[1]);
                ids.add(m.group(1));
            }
            assertEquals(6, ids.size());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void anEditWithoutTheEventNeverRevivesAnEndedEvent() throws Exception {
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            for (int i = 0; i < 6; i++) {
                long id = create(product("겹침" + i, ",\"event_enabled\":1,\"event_started_on\":\"" + today.minusDays(3) + "\",\"event_ended_on\":\"" + today.plusDays(9) + "\",\"bonus_count\":2"));
                var edit = pool.submit(() -> mine(patch("/api/owner/center-pt-products/" + id), product("수정", "")).getStatus());
                var end = pool.submit(() -> mine(post("/api/owner/center-pt-products/" + id + "/end-event"), null).getStatus());
                assertEquals(200, edit.get());
                assertEquals(200, end.get());
                String body = text(mine(get("/api/owner/center-pt-products"), null));
                String mineItem = body.substring(body.indexOf("\"id\":" + id + ","));
                assertTrue(mineItem.substring(0, mineItem.indexOf("\"created_at\"")).contains("\"status\":\"ENDED\""), mineItem);
            }
        } finally {
            pool.shutdownNow();
        }
    }
}
