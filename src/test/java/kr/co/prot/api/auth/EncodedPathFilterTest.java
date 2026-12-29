package kr.co.prot.api.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.atomic.AtomicInteger;
import kr.co.prot.api.common.Dates;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * 역할, 요금, 횟수 제한 필터는 MVC 가 연결하는 경로(% 를 푼 것)로 비교한다. 같은 경로를 인코딩해서 보내도 결과가 같아야 한다.
 * 이용요금 검사에서 빼는 경로는 PHP 의 withoutMiddleware('usable-center') 묶음과 같다
 */
@SpringBootTest
@AutoConfigureMockMvc
class EncodedPathFilterTest {

    static final AtomicInteger IP = new AtomicInteger(1);
    static final String TAG = "encpath-test";
    static final String SEEN = "encpath-visible";
    static final DateTimeFormatter F = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @Autowired JwtIssuer jwt;

    long general;
    long owner;
    long center;
    long notification;

    static String now() {
        return F.format(LocalDateTime.now(Dates.SEOUL).withNano(0));
    }

    long insert(String sql) {
        jdbc.sql(sql).update();
        return jdbc.sql("select last_insert_id()").query(Long.class).single();
    }

    @BeforeEach
    void seed() {
        clean();
        String t = now();
        general = insert("insert into admins (email, name, password, role, created_at, updated_at) values ('" + TAG + System.nanoTime() + "@t.kr', '" + TAG + "', 'x', 'GENERAL', '" + t + "', '" + t + "')");
        owner = insert("insert into owners (contact, email, name, password, created_at, updated_at) values ('0100000" + (int) (Math.random() * 9000 + 1000) + "', '" + TAG + System.nanoTime() + "@t.kr', '" + TAG + "', 'x', '" + t + "', '" + t + "')");
        // 구독이 끝난 센터라 이용할 수 없다
        center = insert("insert into centers (address, business_number, code, name, owner_id, created_at, updated_at) values ('주소', '1', 'E" + (int) (Math.random() * 9000 + 1000) + "', '" + TAG + "', " + owner + ", '" + t + "', '" + t + "')");
        jdbc.sql("update owners set center_id = :c where id = :o").param("c", center).param("o", owner).update();
        insert("insert into center_subscriptions (center_id, status, customer_key, created_at, updated_at) values (" + center + ", 'ENDED', '" + TAG + System.nanoTime() + "', '" + t + "', '" + t + "')");
        // 보여야 하는 본사 공지(모든 지점 대상)와 읽음 처리할 알림
        insert("insert into hq_notices (title, body, created_at, updated_at) values ('" + SEEN + "', '모든 지점', '" + t + "', '" + t + "')");
        notification = insert("insert into notifications (account_type, account_id, type, title, message, created_at, updated_at) values ('owner', " + owner + ", 'TEST', '" + TAG + "', '알림', '" + t + "', '" + t + "')");
    }

    @AfterEach
    void clean() {
        jdbc.sql("delete from hq_notices where title in ('" + TAG + "', '" + SEEN + "')").update();
        jdbc.sql("delete from notifications where title = '" + TAG + "'").update();
        jdbc.sql("delete from center_subscriptions where center_id in (select id from centers where name = '" + TAG + "')").update();
        jdbc.sql("update owners set center_id = null where name = '" + TAG + "'").update();
        jdbc.sql("delete from centers where name = '" + TAG + "'").update();
        jdbc.sql("delete from owners where name = '" + TAG + "'").update();
        jdbc.sql("delete from admins where name = '" + TAG + "'").update();
    }

    MockHttpServletRequestBuilder as(MockHttpServletRequestBuilder b, AccountType type, long id) {
        return b.header("Authorization", "Bearer " + jwt.issue(type, id, "http://x/")).header("X-Real-IP", "10.9.9." + IP.getAndIncrement());
    }

    int status(MockHttpServletRequestBuilder b) throws Exception {
        return mvc.perform(b).andReturn().getResponse().getStatus();
    }

    String body(MockHttpServletRequestBuilder b) throws Exception {
        return mvc.perform(b).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    @Test
    void adminRoleIsCheckedOnEncodedPaths() throws Exception {
        for (String path : new String[] {"/api/admin/admins", "/api/admin/%61dmins", "/api/admin/admin%73", "/api/%61dmin/%61dmins", "/%61pi/admin/admins"}) {
            var b = as(post(URI.create(path)), AccountType.ADMIN, general).contentType("application/json").content("{}");
            assertEquals(403, status(b), path);
        }
        assertEquals("{\"message\":\"권한이 없습니다.\",\"status_code\":403}", body(as(post(URI.create("/api/admin/%61dmins")), AccountType.ADMIN, general).contentType("application/json").content("{}")));
    }

    @Test
    void unusableCenterIsBlockedOnEncodedPaths() throws Exception {
        for (String path : new String[] {"/api/owner/dashboard", "/api/owner/%64ashboard", "/api/%6Fwner/dashboard", "/%61pi/owner/dashboard"}) {
            assertEquals(403, status(as(get(URI.create(path)), AccountType.OWNER, owner)), path);
        }
    }

    @Test
    void paymentScreenAndNotificationPathsStayOpenForUnusableCenter() throws Exception {
        // 이용할 수 없는 센터에서도 이 경로들은 정상 응답(200)이어야 한다. 막히면 403, 다른 오류면 500 이라 문구만 보지 않고 상태를 본다
        for (String path : new String[] {"/api/owner/owners/me", "/api/owner/centers", "/api/owner/center", "/api/owner/subscription", "/api/owner/subscription/payments",
                "/api/owner/hq-notices", "/api/owner/notifications", "/api/owner/notifications/summary", "/api/%6Fwner/notifications/summary"}) {
            assertEquals(200, status(as(get(URI.create(path)), AccountType.OWNER, owner)), path);
        }
        assertTrue(body(as(get(URI.create("/api/owner/hq-notices")), AccountType.OWNER, owner)).contains(SEEN), "보여야 하는 본사 공지");
        assertTrue(body(as(get(URI.create("/api/owner/notifications")), AccountType.OWNER, owner)).contains(TAG), "보여야 하는 알림");
        for (String path : new String[] {"/api/owner/centers/" + center + "/select", "/api/owner/notifications/read-all", "/api/owner/notifications/" + notification + "/read",
                "/api/owner/%63enters/" + center + "/select"}) {
            assertEquals(200, status(as(patch(URI.create(path)), AccountType.OWNER, owner)), path);
        }
        // 센터 저장은 이용할 수 있는 센터만 한다
        var blocked = as(patch(URI.create("/api/owner/center")), AccountType.OWNER, owner);
        assertEquals(403, status(blocked));
        assertTrue(body(as(patch(URI.create("/api/owner/center")), AccountType.OWNER, owner)).contains("이용요금을 결제한 뒤 이용하실 수 있습니다."));
    }

    // 자료 내려받기는 필터를 지나 컨트롤러가 기간을 본다 (끝난 날이 없는 구독은 거절)
    @Test
    void exportPathReachesItsOwnCheckForUnusableCenter() throws Exception {
        for (String path : new String[] {"/api/owner/center-export?type=members", "/api/%6Fwner/center-export?type=members"}) {
            assertTrue(body(as(get(URI.create(path)), AccountType.OWNER, owner)).contains(kr.co.prot.api.owner.CenterExportController.EXPIRED), path);
        }
    }

    @Test
    void selectingAnotherCenterWorksWhileUnusable() throws Exception {
        assertEquals(200, status(as(patch(URI.create("/api/owner/centers/" + center + "/select")), AccountType.OWNER, owner)));
    }

    @Test
    void ownerSeesOnlyNoticesForOwnCenterEvenOnEncodedPath() throws Exception {
        String t = now();
        jdbc.sql("insert into hq_notices (title, body, center_ids, created_at, updated_at) values ('" + TAG + "', '다른 지점만', '[999999999]', '" + t + "', '" + t + "')").update();
        for (String path : new String[] {"/api/owner/hq-notices", "/api/%6Fwner/hq-notices"}) {
            assertFalse(body(as(get(URI.create(path)), AccountType.OWNER, owner)).contains(TAG), path);
        }
    }

    @Test
    void throttleCountsEncodedApiPaths() throws Exception {
        // 인코딩한 /api 경로도 /api 로 센다 (필터가 건너뛰지 않는다)
        var req = new MockHttpServletRequest("GET", "/%61pi/centers");
        assertFalse(new ApiThrottleFilter(500).shouldNotFilter(req));
        assertTrue(new ApiThrottleFilter(500).shouldNotFilter(new MockHttpServletRequest("GET", "/actuator/health")));
    }
}
