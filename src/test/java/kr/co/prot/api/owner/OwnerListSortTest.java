package kr.co.prot.api.owner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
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

    /** 응답의 links.next 를 그대로 따라가며 모은 값의 순서 */
    List<String> pagedOrder(String path, String key, String prefix) throws Exception {
        List<String> out = new ArrayList<>();
        String next = path;
        for (int i = 0; i < 10 && next != null; i++) {
            MockHttpServletResponse r = list(next);
            String body = r.getContentAsString(StandardCharsets.UTF_8);
            assertEquals(200, r.getStatus(), body);
            Matcher m = Pattern.compile("\"" + key + "\":\"(" + prefix + "[^\"]*)\"").matcher(body.substring(0, body.indexOf("\"links\"")));
            while (m.find()) {
                out.add(m.group(1));
            }
            Matcher link = Pattern.compile("\"next\":\"([^\"]*)\"").matcher(body.substring(body.indexOf("\"links\"")));
            if (link.find()) {
                java.net.URI uri = java.net.URI.create(link.group(1).replace("\\/", "/"));
                next = uri.getRawPath() + "?" + uri.getRawQuery();
            } else {
                next = null;
            }
        }
        return out;
    }

    @Test
    void theNextPageLinkKeepsTheSortAndTheFilters() throws Exception {
        for (int i = 1; i <= 5; i++) {
            member("회원" + i, "2026-0" + i + "-01", null);
        }
        assertEquals(List.of("회원1", "회원2", "회원3", "회원4", "회원5"), pagedOrder("/api/owner/center-users?sort=oldest&per_page=2", "name", "회원"));
        assertEquals(List.of("회원5", "회원4", "회원3", "회원2", "회원1"), pagedOrder("/api/owner/center-users?per_page=2", "name", "회원"));
        for (int i = 1; i <= 5; i++) {
            long cu = member("상담" + i, "2026-01-01", null);
            jdbc.sql("insert into consultations (center_id, center_user_id, purpose, visited_at, status, created_at, updated_at) values (:c, :m, 'MEMBERSHIP', :v, 'PENDING', :n, :n)")
                    .param("c", center).param("m", cu).param("v", "2026-07-0" + i + " 10:00:00").param("n", "2026-05-0" + i + " 10:00:00").update();
        }
        assertEquals(List.of("상담1", "상담2", "상담3", "상담4", "상담5"), pagedOrder("/api/owner/consultations?sort=oldest&per_page=2", "name", "상담"));
        assertEquals(List.of("상담5", "상담4", "상담3", "상담2", "상담1"), pagedOrder("/api/owner/consultations?sort=visit&per_page=2", "name", "상담").stream().sorted(java.util.Comparator.reverseOrder()).toList());
        for (int i = 0; i < 5; i++) {
            insert("insert into notices (center_id, owner_id, type, title, audiences, published_at, created_at, updated_at) values (" + center + ", " + owner + ", 'NOTICE', '공지" + (char) ('A' + i) + "', '[\"USER\"]', '2026-05-0" + (i + 1) + " 10:00:00', '2026-05-0" + (i + 1) + " 10:00:00', '" + now + "')");
        }
        assertEquals(List.of("공지A", "공지B", "공지C", "공지D", "공지E"), pagedOrder("/api/owner/notices?sort=oldest&per_page=2", "title", "공지"));
    }

    @Test
    void trainerUserListsRefuseABadSortAndCarryTheNextEndDate() throws Exception {
        long trainer = insert("insert into trainers (name, contact, trainer_code) values ('" + TAG + "', '01000007778', 'Q" + (IP.get() % 9000 + 1000) + "')");
        long centerTrainer = insert("insert into center_trainers (center_id, trainer_id, status, joined_on) values (" + center + ", " + trainer + ", 'ACTIVE', '2026-01-01')");
        long cu = member("담당회원", "2026-01-01", 12);
        jdbc.sql("insert into trainer_users (trainer_id, center_user_id, source, created_at, updated_at) values (:t, :c, 'CODE', :n, :n)").param("t", trainer).param("c", cu).param("n", now).update();
        try {
            String owner = "/api/owner/center-trainers/" + centerTrainer + "/users";
            assertEquals(422, list(owner + "?sort=nope").getStatus());
            for (String sort : List.of("recent", "name", "schedule", "expiring")) {
                assertEquals(200, list(owner + "?sort=" + sort).getStatus(), sort);
            }
            String body = list(owner + "?sort=expiring").getContentAsString(StandardCharsets.UTF_8);
            assertTrue(body.contains("\"next_end_on\":\"" + today.plusDays(12) + "\""), body);
            MockHttpServletResponse own = mvc.perform(get("/api/trainer/users?sort=nope").header("X-Center-Id", center).header("Authorization", "Bearer " + jwt.issue(AccountType.TRAINER, trainer, "http://x/"))
                    .header("X-Real-IP", "10.9.7." + IP.getAndIncrement())).andReturn().getResponse();
            assertEquals(422, own.getStatus(), own.getContentAsString(StandardCharsets.UTF_8));
        } finally {
            jdbc.sql("delete from trainer_users where trainer_id = :t").param("t", trainer).update();
            jdbc.sql("delete from center_trainers where trainer_id = :t").param("t", trainer).update();
            jdbc.sql("delete from trainers where id = :t").param("t", trainer).update();
        }
    }
}
