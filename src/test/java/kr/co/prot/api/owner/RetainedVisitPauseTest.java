package kr.co.prot.api.owner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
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

/** 탈퇴 회원의 출석을 분리 보관한 뒤에는, 명부에 남은 마지막 방문일 이전부터 소급하는 휴회를 보류한다 */
@SpringBootTest
@AutoConfigureMockMvc
class RetainedVisitPauseTest {

    static final String TAG = "retained-pause-test";
    static final AtomicInteger IP = new AtomicInteger(1);

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @Autowired JwtIssuer jwt;

    long owner, center;
    final LocalDate today = LocalDate.now();
    final String now = LocalDateTime.now().withNano(0).toString().replace('T', ' ');

    long insert(String sql) {
        jdbc.sql(sql).update();
        return jdbc.sql("select last_insert_id()").query(Long.class).single();
    }

    @BeforeEach
    void seed() {
        owner = insert("insert into owners (name, contact, email, password) values ('" + TAG + "', '01000007781', '" + TAG + "@x.kr', 'x')");
        String code;
        do {
            code = "P" + String.format("%04d", java.util.concurrent.ThreadLocalRandom.current().nextInt(10000));
        } while (jdbc.sql("select count(*) from centers where code = :c").param("c", code).query(Long.class).single() > 0);
        center = insert("insert into centers (owner_id, name, code, business_number, address) values (" + owner + ", '" + TAG + "', '" + code + "', '7777777781', '서울')");
        jdbc.sql("insert into center_subscriptions (center_id, customer_key, is_exempt, status) values (:c, :k, 1, 'PENDING')").param("c", center).param("k", TAG + System.nanoTime()).update();
    }

    @AfterEach
    void clean() {
        for (String t : List.of("membership_pauses", "memberships", "center_users", "center_subscriptions")) {
            jdbc.sql("delete from " + t + " where center_id = :c").param("c", center).update();
        }
        jdbc.sql("delete from centers where id = :c").param("c", center).update();
        jdbc.sql("delete from owners where id = :o").param("o", owner).update();
    }

    /** 앱 계정 없이(탈퇴 뒤 분리 보관) 마지막 방문일만 남은 회원. 이용 중인 회원권이 있다 */
    long member(String name, String contact, String lastVisitedOn) {
        long cu = insert("insert into center_users (center_id, name, contact, joined_on, last_visited_on, created_at, updated_at) values (" + center + ", '" + name + "', '" + contact + "', '" + today.minusDays(90) + "', "
                + (lastVisitedOn == null ? "null" : "'" + lastVisitedOn + "'") + ", '" + now + "', '" + now + "')");
        insert("insert into memberships (center_id, center_user_id, name, months, price, started_on, ended_on, pause_rule, created_at, updated_at) values (" + center + ", " + cu + ", '일반', 6, 0, '" + today.minusDays(60) + "', '" + today.plusDays(60)
                + "', '{\"is_allowed\":1,\"count\":3,\"max_days\":30,\"total_days\":null}', '" + now + "', '" + now + "')");
        return cu;
    }

    MockHttpServletResponse call(MockHttpServletRequestBuilder b, String body) throws Exception {
        b.header("X-Center-Id", center).header("Authorization", "Bearer " + jwt.issue(AccountType.OWNER, owner, "http://x/")).header("X-Real-IP", "10.9.7." + IP.getAndIncrement());
        return mvc.perform(body == null ? b : b.contentType("application/json").content(body)).andReturn().getResponse();
    }

    static String text(MockHttpServletResponse r) throws Exception {
        return r.getContentAsString(StandardCharsets.UTF_8);
    }

    @Test
    void aRetroactivePauseFromBeforeTheLastVisitIsHeld() throws Exception {
        long held = member("보류", "01000007704", today.minusDays(4).toString());
        String retro = "\"retro_reason\":\"입원\"";
        MockHttpServletResponse r = call(post("/api/owner/membership-pauses"), "{\"center_user_id\":" + held + ",\"started_on\":\"" + today.minusDays(5) + "\",\"ended_on\":\"" + today.minusDays(3) + "\"," + retro + "}");
        assertEquals(403, r.getStatus(), text(r));
        assertTrue(text(r).contains("출석 기록을 분리 보관해"), text(r));
        assertEquals(0, jdbc.sql("select count(*) from membership_pauses where center_user_id = :c").param("c", held).query(Long.class).single());
        // 마지막 방문일 다음 날부터의 소급은 이용 기록이 없다고 볼 수 있어 등록된다
        MockHttpServletResponse ok = call(post("/api/owner/membership-pauses"), "{\"center_user_id\":" + held + ",\"started_on\":\"" + today.minusDays(3) + "\",\"ended_on\":\"" + today.minusDays(2) + "\"," + retro + "}");
        assertEquals(200, ok.getStatus(), text(ok));
        // 마지막 방문일이 없는 회원(출석을 분리 보관하지 않은 회원)은 그대로 소급할 수 있다
        long none = member("없음", "01000007705", null);
        MockHttpServletResponse free = call(post("/api/owner/membership-pauses"), "{\"center_user_id\":" + none + ",\"started_on\":\"" + today.minusDays(5) + "\",\"ended_on\":\"" + today.minusDays(3) + "\"," + retro + "}");
        assertEquals(200, free.getStatus(), text(free));
    }
}
