package kr.co.prot.api.notice;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.List;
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
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** 대표 공지 저장 — 상단 배너 3개 제한, 게시 알림은 한 번만(저장 직후와 다시 고쳐도), 지난 예약 시각 거절, 게시 시각 유지 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {"prot.media.storage=local", "prot.media.local-root=build/test-media"})
class NoticeWriteTest {

    static final AtomicInteger IP = new AtomicInteger(1);
    static final AtomicInteger SEQ = new AtomicInteger(1);
    static final String TAG = "notice-write-test";

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @Autowired JwtIssuer jwt;

    long owner;
    long center;
    long user;

    long insert(String sql) {
        jdbc.sql(sql).update();
        return jdbc.sql("select last_insert_id()").query(Long.class).single();
    }

    @BeforeEach
    void seed() {
        clean();
        String t = LocalDateTime.now(Dates.SEOUL).withNano(0).toString().replace('T', ' ');
        owner = insert("insert into owners (contact, email, name, password, created_at, updated_at) values ('0100000" + (int) (Math.random() * 9000 + 1000) + "', '" + TAG + System.nanoTime() + "@t.kr', '" + TAG + "', 'x', '" + t + "', '" + t + "')");
        center = insert("insert into centers (address, business_number, code, name, owner_id, created_at, updated_at) values ('주소', '1', 'N" + String.format("%04d", SEQ.getAndIncrement() % 10000) + "', '" + TAG + "', " + owner + ", '" + t + "', '" + t + "')");
        insert("insert into center_subscriptions (center_id, is_exempt, status, customer_key, created_at, updated_at) values (" + center + ", 0, 'ACTIVE', '" + TAG + System.nanoTime() + "', '" + t + "', '" + t + "')");
        user = insert("insert into users (name, center_id, created_at, updated_at) values ('" + TAG + "', " + center + ", '" + t + "', '" + t + "')");
        insert("insert into center_users (center_id, user_id, contact, joined_on, name, created_at, updated_at) values (" + center + ", " + user + ", '01011112222', '" + t.substring(0, 10) + "', '" + TAG + "회원', '" + t + "', '" + t + "')");
        jdbc.sql("update owners set center_id = " + center + " where id = " + owner).update();
    }

    @AfterEach
    void clean() {
        jdbc.sql("delete from notifications where (account_type = 'owner' and account_id in (select id from owners where name = '" + TAG + "')) or (account_type = 'user' and account_id in (select id from users where name = '" + TAG + "'))").update();
        jdbc.sql("delete from notices where center_id in (select id from centers where name = '" + TAG + "')").update();
        jdbc.sql("delete from center_users where name = '" + TAG + "회원'").update();
        jdbc.sql("delete from center_subscriptions where center_id in (select id from centers where name = '" + TAG + "')").update();
        jdbc.sql("update owners set center_id = null where name = '" + TAG + "'").update();
        jdbc.sql("delete from centers where name = '" + TAG + "'").update();
        jdbc.sql("delete from owners where name = '" + TAG + "'").update();
        jdbc.sql("delete from users where name = '" + TAG + "'").update();
    }

    MockHttpServletRequestBuilder auth(MockHttpServletRequestBuilder b, String json) {
        return b.header("Authorization", "Bearer " + jwt.issue(AccountType.OWNER, owner, "http://x/")).header("X-Real-IP", "10.4.4." + IP.getAndIncrement()).contentType(MediaType.APPLICATION_JSON).content(json);
    }

    String body(String status, String extra) {
        return "{\"type\":\"NOTICE\",\"title\":\"공지\",\"description\":\"본문\",\"status\":\"" + status + "\",\"is_banner\":false,\"is_push\":false,\"audiences\":[\"ALL\"]" + extra + "}";
    }

    org.springframework.mock.web.MockHttpServletResponse send(MockHttpServletRequestBuilder b) throws Exception {
        return mvc.perform(b).andReturn().getResponse();
    }

    long count(String sql) {
        return jdbc.sql(sql).query(Long.class).single();
    }

    @Test
    void bannerLimitIsThreeAndWritesNothingWhenFull() throws Exception {
        for (int i = 0; i < 3; i++) {
            assertEquals(200, send(auth(post("/api/owner/notices"), body("PUBLISHED", ",\"is_banner\":true").replace("\"is_banner\":false,", ""))).getStatus());
        }
        var res = send(auth(post("/api/owner/notices"), body("PUBLISHED", ",\"is_banner\":true").replace("\"is_banner\":false,", "")));
        assertEquals(403, res.getStatus());
        assertTrue(res.getContentAsString(StandardCharsets.UTF_8).contains("상단 배너는 최대 3개까지 노출할 수 있습니다."));
        assertEquals(3, count("select count(*) from notices where center_id = " + center));
        // 임시저장은 배너 수에 들지 않는다
        assertEquals(200, send(auth(post("/api/owner/notices"), body("DRAFT", ",\"is_banner\":true").replace("\"is_banner\":false,", ""))).getStatus());
        // 이미 배너인 글을 고칠 때는 자기 자신을 세지 않는다
        long first = jdbc.sql("select min(id) from notices where center_id = :c").param("c", center).query(Long.class).single();
        assertEquals(200, send(auth(patch("/api/owner/notices/" + first), body("PUBLISHED", ",\"is_banner\":true").replace("\"is_banner\":false,", "").replace("공지", "바뀐 제목"))).getStatus());
    }

    @Test
    void pushIsSentOnceEvenWhenTheNoticeIsEditedAgain() throws Exception {
        var res = send(auth(post("/api/owner/notices"), body("PUBLISHED", "").replace("\"is_push\":false", "\"is_push\":true")));
        assertEquals(200, res.getStatus(), res.getContentAsString(StandardCharsets.UTF_8));
        long id = jdbc.sql("select id from notices where center_id = :c").param("c", center).query(Long.class).single();
        assertEquals(1, count("select count(*) from notices where id = " + id + " and pushed_at is not null"));
        assertEquals(1, count("select count(*) from notifications where account_type = 'user' and account_id = " + user + " and type = 'NOTICE_PUBLISHED'"));
        assertEquals(1, count("select count(*) from notifications where account_type = 'owner' and account_id = " + owner + " and type = 'OWNER_NOTICE_PUBLISHED'"));
        // 다시 고쳐도 알림은 두 번 가지 않는다
        assertEquals(200, send(auth(patch("/api/owner/notices/" + id), body("PUBLISHED", "").replace("\"is_push\":false", "\"is_push\":true").replace("공지", "수정한 공지"))).getStatus());
        assertEquals(1, count("select count(*) from notifications where account_type = 'user' and account_id = " + user + " and type = 'NOTICE_PUBLISHED'"));
        // 게시 시각은 그대로다
        String publishedAt = jdbc.sql("select cast(published_at as char) from notices where id = :i").param("i", id).query(String.class).single();
        Thread.sleep(1100);
        assertEquals(200, send(auth(patch("/api/owner/notices/" + id), body("PUBLISHED", "").replace("\"is_push\":false", "\"is_push\":true").replace("공지", "또 수정"))).getStatus());
        assertEquals(publishedAt, jdbc.sql("select cast(published_at as char) from notices where id = :i").param("i", id).query(String.class).single());
    }

    @Test
    void pastScheduleIsRefusedAndSavedScheduleSendsNothingYet() throws Exception {
        var past = send(auth(post("/api/owner/notices"), body("SCHEDULED", ",\"published_at\":\"2020-01-01 10:00:00\"")));
        assertEquals(403, past.getStatus());
        assertTrue(past.getContentAsString(StandardCharsets.UTF_8).contains("예약 시각은 지금 이후여야 합니다."));
        assertEquals(0, count("select count(*) from notices where center_id = " + center));
        assertEquals(200, send(auth(post("/api/owner/notices"), body("SCHEDULED", ",\"published_at\":\"2099-01-01 10:00:00\"").replace("\"is_push\":false", "\"is_push\":true"))).getStatus());
        assertEquals(0, count("select count(*) from notifications where account_type = 'user' and account_id = " + user));
        assertEquals(1, count("select count(*) from notices where center_id = " + center + " and pushed_at is null"));
    }

    @Test
    void timeOutOfRangeIsRefusedWith422AndOverflowTimesRollOverLikePhp() throws Exception {
        // PHP strtotime 은 시 25, 분 60, 초 61, 오프셋 +25:00, +99:99 를 읽지 못한다 (500 이 아니라 422)
        for (String bad : new String[] {"2099-02-01 23:60:00", "2099-02-01 25:00:00", "2099-02-01 23:59:61", "2099-02-01 25:61:61", "2099-02-01T10:00:00+25:00", "2099-02-01T10:00:00+99:99", "2099-02-01T10:00:00+09:60"}) {
            for (String field : new String[] {"published_at", "started_on", "ended_on"}) {
                String extra = field.equals("published_at") ? ",\"published_at\":\"" + bad + "\"" : ",\"" + field + "\":\"" + bad + "\"";
                var res = send(auth(post("/api/owner/notices"), body(field.equals("published_at") ? "SCHEDULED" : "PUBLISHED", extra)));
                assertEquals(422, res.getStatus(), field + " " + bad + " " + res.getContentAsString(StandardCharsets.UTF_8));
            }
        }
        assertEquals(0, count("select count(*) from notices where center_id = " + center));
        // 24시, 23:59:60 은 읽히고 다음 날로 넘어간다. 오프셋 +24:00 도 읽힌다 (ZoneOffset 의 한도 +18:00 을 넘어도 죽지 않는다)
        assertEquals(200, send(auth(post("/api/owner/notices"), body("SCHEDULED", ",\"published_at\":\"2099-02-01 24:00:00\""))).getStatus());
        assertEquals("2099-02-02 00:00:00", jdbc.sql("select cast(published_at as char) from notices where center_id = :c order by id desc limit 1").param("c", center).query(String.class).single());
        assertEquals(200, send(auth(post("/api/owner/notices"), body("SCHEDULED", ",\"published_at\":\"2099-02-01 23:59:60\""))).getStatus());
        assertEquals("2099-02-02 00:00:00", jdbc.sql("select cast(published_at as char) from notices where center_id = :c order by id desc limit 1").param("c", center).query(String.class).single());
        assertEquals(200, send(auth(post("/api/owner/notices"), body("SCHEDULED", ",\"published_at\":\"2099-02-01T10:00:00+24:00\""))).getStatus());
        assertEquals("2099-02-01 10:00:00", jdbc.sql("select cast(published_at as char) from notices where center_id = :c order by id desc limit 1").param("c", center).query(String.class).single());
        assertEquals(200, send(auth(post("/api/owner/notices"), body("PUBLISHED", ",\"started_on\":\"2098-12-01 24:00:00\",\"ended_on\":\"2099-03-01 24:00:00\""))).getStatus());
        assertEquals("2098-12-02/2099-03-02", jdbc.sql("select concat(started_on, '/', ended_on) from notices where center_id = :c order by id desc limit 1").param("c", center).query(String.class).single());
    }

    @Test
    void hugeAudienceListIsCheckedInLinearTime() throws Exception {
        StringBuilder list = new StringBuilder("[");
        for (int i = 0; i < 40000; i++) {
            list.append(i == 0 ? "" : ",").append("\"ALL\"");
        }
        list.append("]");
        long t = System.nanoTime();
        var res = send(auth(post("/api/owner/notices"), body("PUBLISHED", "").replace("[\"ALL\"]", list.toString())));
        long ms = (System.nanoTime() - t) / 1_000_000;
        assertEquals(422, res.getStatus());
        assertTrue(ms < 5000, "4만 개 중복 검사가 " + ms + "ms 걸렸다 (제곱으로 느려지면 수 초)");
        assertEquals(0, count("select count(*) from notices where center_id = " + center));
    }

    @Test
    void bigAudienceArrayGetsSmallErrorResponseAndOverTheItemLimitIsRefused() throws Exception {
        StringBuilder list = new StringBuilder("[");
        for (int i = 0; i < 9000; i++) {
            list.append(i == 0 ? "" : ",").append("\"X").append(i).append('"');
        }
        list.append("]");
        var res = send(auth(post("/api/owner/notices"), body("PUBLISHED", "").replace("[\"ALL\"]", list.toString())));
        String text = res.getContentAsString(StandardCharsets.UTF_8);
        assertEquals(422, res.getStatus());
        assertTrue(text.length() < 60_000, "응답이 " + text.length() + "자");
        assertTrue(text.startsWith("{\"message\":\"선택한 audiences.0이(가) 올바르지 않습니다. (외 8999건)\"") || text.contains("(외 8999건)"), text.substring(0, 120));
        // 값이 1만 개를 넘으면 읽기 전에 막는다
        list.setLength(0);
        list.append("[");
        for (int i = 0; i < 10001; i++) {
            list.append(i == 0 ? "" : ",").append("\"ALL\"");
        }
        list.append("]");
        var over = send(auth(post("/api/owner/notices"), body("PUBLISHED", "").replace("[\"ALL\"]", list.toString())));
        assertEquals(422, over.getStatus());
        assertTrue(over.getContentAsString(StandardCharsets.UTF_8).contains("요청 항목이 너무 많습니다."));
        assertEquals(0, count("select count(*) from notices where center_id = " + center));
    }
}
