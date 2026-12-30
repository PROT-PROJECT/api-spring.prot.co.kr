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

/** 탈퇴 회원의 출석을 분리 보관한 뒤에도 명부에 남은 마지막 방문일로 휴면을 가린다 */
@SpringBootTest
@AutoConfigureMockMvc
class RetainedVisitTest {

    static final String TAG = "retained-visit-test";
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
        owner = insert("insert into owners (name, contact, email, password) values ('" + TAG + "', '01000007771', '" + TAG + "@x.kr', 'x')");
        String code;
        do {
            code = "R" + String.format("%04d", java.util.concurrent.ThreadLocalRandom.current().nextInt(10000));
        } while (jdbc.sql("select count(*) from centers where code = :c").param("c", code).query(Long.class).single() > 0);
        center = insert("insert into centers (owner_id, name, code, business_number, address) values (" + owner + ", '" + TAG + "', '" + code + "', '7777777771', '서울')");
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
    void aRecentRetainedVisitKeepsTheMemberActive() throws Exception {
        member("최근방문", "01000007701", today.minusDays(3).toString());
        member("오래전방문", "01000007702", today.minusDays(40).toString());
        member("방문없음", "01000007703", null);
        String active = text(call(get("/api/owner/center-users?status=ACTIVE"), null));
        String dormant = text(call(get("/api/owner/center-users?status=DORMANT"), null));
        assertTrue(active.contains("최근방문") && !active.contains("오래전방문") && !active.contains("방문없음"), active);
        assertTrue(!dormant.contains("최근방문") && dormant.contains("오래전방문") && dormant.contains("방문없음"), dormant);
    }
}
