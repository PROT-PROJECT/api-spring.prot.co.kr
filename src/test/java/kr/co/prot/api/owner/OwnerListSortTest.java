package kr.co.prot.api.owner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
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

/** 대표 웹 목록 정렬: 회원, 상담 신청, 공지 */
@SpringBootTest
@AutoConfigureMockMvc
class OwnerListSortTest {

    static final String TAG = "sort-test";
    static final AtomicInteger IP = new AtomicInteger(1);

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @Autowired JwtIssuer jwt;

    long owner, center;
    final String now = LocalDateTime.now().withNano(0).toString().replace('T', ' ');
    final LocalDate today = LocalDate.now();

    long insert(String sql) {
        jdbc.sql(sql).update();
        return jdbc.sql("select last_insert_id()").query(Long.class).single();
    }

    @BeforeEach
    void seed() {
        owner = insert("insert into owners (name, contact, email, password) values ('" + TAG + "', '01000007777', '" + TAG + "@x.kr', 'x')");
        String code;
        do {
            code = "Z" + String.format("%04d", java.util.concurrent.ThreadLocalRandom.current().nextInt(10000));
        } while (jdbc.sql("select count(*) from centers where code = :c").param("c", code).query(Long.class).single() > 0);
        center = insert("insert into centers (owner_id, name, code, business_number, address) values (" + owner + ", '" + TAG + "', '" + code + "', '7777777777', '서울')");
        jdbc.sql("insert into center_subscriptions (center_id, customer_key, is_exempt, status) values (:c, :k, 1, 'PENDING')").param("c", center).param("k", TAG + System.nanoTime()).update();
    }

    @AfterEach
    void clean() {
        jdbc.sql("delete from notice_views where notice_id in (select id from notices where center_id = :c)").param("c", center).update();
        for (String t : List.of("notices", "consultations", "memberships", "center_users", "center_subscriptions")) {
            jdbc.sql("delete from " + t + " where center_id = :c").param("c", center).update();
        }
        jdbc.sql("delete from centers where id = :c").param("c", center).update();
        jdbc.sql("delete from owners where id = :o").param("o", owner).update();
    }

    MockHttpServletResponse list(String path) throws Exception {
        return mvc.perform(get(path).header("X-Center-Id", center).header("Authorization", "Bearer " + jwt.issue(AccountType.OWNER, owner, "http://x/"))
                .header("X-Real-IP", "10.9.7." + IP.getAndIncrement())).andReturn().getResponse();
    }

    /** 응답에서 token 으로 시작하는 값이 나온 순서 */
    List<String> order(String path, String key, String prefix) throws Exception {
        MockHttpServletResponse r = list(path);
        String body = r.getContentAsString(StandardCharsets.UTF_8);
        assertEquals(200, r.getStatus(), body);
        List<String> out = new ArrayList<>();
        Matcher m = Pattern.compile("\"" + key + "\":\"(" + prefix + "[^\"]*)\"").matcher(body);
        while (m.find()) {
            if (!out.contains(m.group(1))) {
                out.add(m.group(1));
            }
        }
        return out;
    }

    long member(String name, String joinedOn, Integer membershipEndsInDays) {
        long id = insert("insert into center_users (center_id, name, contact, joined_on, created_at, updated_at) values (" + center + ", '" + name + "', '0109998" + String.format("%04d", Math.abs(name.hashCode()) % 10000) + "', '" + joinedOn + "', '" + now + "', '" + now + "')");
        if (membershipEndsInDays != null) {
            jdbc.sql("insert into memberships (center_id, center_user_id, name, months, price, started_on, ended_on, created_at, updated_at) values (:c, :m, '일반', 1, 0, :s, :e, :n, :n)")
                    .param("c", center).param("m", id).param("s", today.minusDays(20).toString()).param("e", today.plusDays(membershipEndsInDays).toString()).param("n", now).update();
        }
        return id;
    }

    @Test
    void membersCanBeSortedAndABadSortIsRefused() throws Exception {
        member("회원다", "2026-03-01", 10);
        member("회원가", "2026-01-01", 3);
        member("회원나", "2026-02-01", null);
        member("회원라", "2026-04-01", -2);
        assertEquals(List.of("회원라", "회원다", "회원나", "회원가"), order("/api/owner/center-users", "name", "회원"));
        assertEquals(List.of("회원가", "회원나", "회원다", "회원라"), order("/api/owner/center-users?sort=oldest", "name", "회원"));
        assertEquals(List.of("회원가", "회원나", "회원다", "회원라"), order("/api/owner/center-users?sort=name", "name", "회원"));
        // 만료가 가까운 순, 이미 끝났거나 회원권이 없으면 뒤로
        assertEquals(List.of("회원가", "회원다"), order("/api/owner/center-users?sort=expiring", "name", "회원").subList(0, 2));
        // 상태로 거를 때도 같은 정렬
        assertEquals("회원가", order("/api/owner/center-users?sort=expiring&status=EXPIRING", "name", "회원").get(0));
        assertEquals(422, list("/api/owner/center-users?sort=nope").getStatus());
    }

    @Test
    void consultationsCanBeSorted() throws Exception {
        long a = member("상담다", "2026-01-01", null);
        long b = member("상담가", "2026-01-01", null);
        long c = member("상담나", "2026-01-01", null);
        String[][] rows = {{String.valueOf(a), "2026-05-01 10:00:00", "2026-07-03 10:00:00"}, {String.valueOf(b), "2026-05-03 10:00:00", "2026-07-02 10:00:00"}, {String.valueOf(c), "2026-05-02 10:00:00", "2026-07-01 10:00:00"}};
        for (String[] r : rows) {
            jdbc.sql("insert into consultations (center_id, center_user_id, purpose, visited_at, status, created_at, updated_at) values (:c, :m, 'MEMBERSHIP', :v, 'PENDING', :cr, :cr)")
                    .param("c", center).param("m", Long.parseLong(r[0])).param("v", r[2]).param("cr", r[1]).update();
        }
        assertEquals(List.of("상담가", "상담나", "상담다"), order("/api/owner/consultations", "name", "상담"));
        assertEquals(List.of("상담다", "상담나", "상담가"), order("/api/owner/consultations?sort=oldest", "name", "상담"));
        assertEquals(List.of("상담나", "상담가", "상담다"), order("/api/owner/consultations?sort=visit", "name", "상담"));
        assertEquals(List.of("상담가", "상담나", "상담다"), order("/api/owner/consultations?sort=name", "name", "상담"));
        assertEquals(422, list("/api/owner/consultations?sort=nope").getStatus());
    }

    @Test
    void noticesCanBeSortedByViews() throws Exception {
        long[] ids = new long[3];
        String[] created = {"2026-05-01 10:00:00", "2026-05-02 10:00:00", "2026-05-03 10:00:00"};
        for (int i = 0; i < 3; i++) {
            ids[i] = insert("insert into notices (center_id, owner_id, type, title, audiences, published_at, created_at, updated_at) values (" + center + ", " + owner + ", 'NOTICE', '공지" + (char) ('A' + i) + "', '[\"USER\"]', '" + created[i] + "', '" + created[i] + "', '" + created[i] + "')");
        }
        int[] views = {0, 2, 1};
        for (int i = 0; i < 3; i++) {
            for (int v = 0; v < views[i]; v++) {
                jdbc.sql("insert into notice_views (notice_id, account_type, account_id, viewed_on) values (:n, 'user', :a, :d)").param("n", ids[i]).param("a", 9000 + v).param("d", today.toString()).update();
            }
        }
        assertEquals(List.of("공지C", "공지B", "공지A"), order("/api/owner/notices", "title", "공지"));
        assertEquals(List.of("공지A", "공지B", "공지C"), order("/api/owner/notices?sort=oldest", "title", "공지"));
        assertEquals(List.of("공지B", "공지C", "공지A"), order("/api/owner/notices?sort=views", "title", "공지"));
        assertEquals(422, list("/api/owner/notices?sort=nope").getStatus());
    }
}
